package bpipe.executor

import groovy.transform.CompileStatic

import groovy.util.logging.Log;
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Semaphore
import java.util.regex.Matcher
import java.util.regex.Pattern

import bpipe.Command;
import bpipe.CommandProcessor
import bpipe.Concurrency;
import bpipe.Config
import bpipe.Pipeline
import bpipe.PipelineContext;
import bpipe.PipelineDevRetry
import bpipe.ResourceUnit;
import bpipe.Runner
import bpipe.Utils
import bpipe.layers.CommandLayers
import bpipe.layers.HostHooks
import bpipe.processors.CondaEnvContainerWrapper
import bpipe.processors.DockerContainerWrapper
import bpipe.processors.EnvironmentVariableSetter
import bpipe.processors.SecretsResolver
import bpipe.processors.UvEnvWrapper
import bpipe.processors.MemoryLimitReplacer
import bpipe.processors.SingularityContainerWrapper
import bpipe.processors.StagingProcessor
import bpipe.processors.StorageResolver
import bpipe.processors.ThreadAllocationReplacer
import bpipe.storage.StorageLayer
import bpipe.RescheduleResult
import bpipe.PipelineError
import bpipe.PipelinePausedException
import bpipe.RegionValue

/**
 * Wraps another CommandExecutor and adds concurrency control to it
 * so that the command will not execute if it would violate the concurrency 
 * restrictions configured by the user.
 * 
 * @author ssadedin
 */
@Log
class ThrottledDelegatingCommandExecutor implements CommandExecutor {
    
    public static final long serialVersionUID = 4057750835163512598L
    
    /**
     * The level of concurrency that will be reserved for executing the command
     */
    List<ResourceUnit> resources
    
    transient Appendable outputLog = null
    
    /**
     * The output log to which stderr will be written
     */
    transient Appendable errorLog = null
     
    /**
     * If true, command is only actually executed when "waitFor()" is called
     * This is necessary to avoid deadlocks when multiple commands are run
     * simultaneously inside a single resource usage block 
     * (see {@link PipelineContext#multiExec(java.util.List)}
     */
    boolean deferred = false
    
    CommandExecutor commandExecutor
    
    /**
     * Set if this job has been rescheduled
     */
    transient CommandExecutor rescheduledExecutor
    
    /**
     * Set by the waitFor() method to indicate if reschedule was successful
     */
    transient bpipe.RescheduleResult rescheduleResult
    
    /**
     * This lock controls concurrency so that we do not try to launch too many concurrent jobs.
     * On some scheduling systems this can cause failures in an of itself.
     */
    private static Semaphore jobLaunchLock = new Semaphore(1)
    
    // Stored parameters that are cached from the original "start" command
    // and used when "waitFor" is called
    Map cfg
    Command command

    /**
     * Hooks contributed by processors that run in this process around the command, or
     * null if there are none. Saved with the command so that a resumed command completes
     * the hooks started by an earlier Bpipe process.
     */
    HostHooks hostHooks
    
    ThrottledDelegatingCommandExecutor(CommandExecutor delegateTo, Map resources) {
        
        // Note that the sort here is vital to avoid deadlocks - it ensures 
        // that resources are always allocated in the same order
        this.resources = resources.values()*.clone().sort { it.key }
        this.commandExecutor = delegateTo
    }
    
    /**
     * Acquire the number of configured concurrency permits and then call
     * the delegate {@link CommandExecutor#start(java.util.Map, String, String, String, java.io.File)}
     */
    @Override
    void start(Map cfg, Command cmd, Appendable outputLog, Appendable errorLog) {
        this.command = cmd
        this.outputLog = outputLog
        this.errorLog = errorLog
        this.cfg = cfg
        if(!deferred) {
            doStart(cfg,cmd)
        }
    }
    
    /**
     * Resolve final variables and invoke the the wrapped / delegated start 
     */
    @CompileStatic
    void doStart(Map cfg, Command cmd) {
        
        if(cmd.name in Config.config.devAt || bpipe.Runner.devMode) {
            
            if(cmd.name in Runner.devSkip) {
                log.info("Skipping dev of command $cmd.id ($cmd.name) because it is in the dev skip list")
            }
            else
                enterDevLoop(cfg,cmd)
        }

        prepareCommand(cmd)

        Pipeline pipeline = bpipe.Pipeline.currentRuntimePipeline.get()
        pipeline.isIdle = false

        if(bpipe.Runner.testMode || bpipe.Config.config.breakTriggered) {
            triggerBreak(cmd, cfg)
        }

        // Before the host hooks: nothing should be transferred for a command that won't run
        if(cmd.stubPlan != null) {
            startStubbed(cfg, cmd)
            this.command.save()
            return
        }

        // Outside the launch lock: hooks may take a long time (eg: uploads)
        startHostHooks(cmd)
        
        Semaphore lock = commandExecutor.getLaunchLock() ?: jobLaunchLock        
        lock.acquire()
        try {
            if(cfg.containsKey('jobLaunchSeparationMs')) {
                Thread.sleep((int)cfg.jobLaunchSeparationMs)
            }
            
            if(Runner.isPaused()) {
                throw new PipelinePausedException()
            }
             
            if(outputLog instanceof bpipe.OutputLog)
                outputLog.flush()

            commandExecutor.start(cfg, this.command, outputLog, errorLog)
        }
        catch(Throwable t) {
            // The command will never complete, so complete the hooks now
            if(hostHooks != null)
                hostHooks.afterComplete(cmd, 1, errorLog)
            throw t
        }
        finally {
            lock.release()
        }
        
        this.command.save()
    } 

    /**
     * Satisfy the command's outputs by copying stub files instead of running it.
     * <p>
     * By the time this is called the command has been through all of its normal processing:
     * resources have been allocated and $threads / $memory substituted, environment, conda and
     * container wrappers applied, beforeRun hooks run. Errors in any of that surface just as
     * they would for a real run. Only the execution of the command itself is replaced: the
     * resolved command is printed and recorded as {@link Command#originalCommand}, and a script
     * copying the stub files is run instead. The copy always runs locally, since there is no
     * reason to submit a file copy to a cluster (and the stub directory may not be visible there).
     * <p>
     * The resources allocated to the command are held until the copy completes and are
     * released in the usual way by {@link #waitFor}.
     */
    @CompileStatic
    private void startStubbed(Map cfg, Command cmd) {

        // As the user sees it, without the launch wrapping that will not be used
        cmd.originalCommand = cmd.displayCommand

        String stageInfo = cmd.branch?.name ? "Stage $cmd.name in branch $cmd.branch.name" : "Stage $cmd.name"
        String msg = "$stageInfo using stub outputs from ${cmd.stubPlan.stubDirs.join(', ')} instead of executing:\n\n        $cmd.originalCommand\n"
        List<String> indexFiles = cmd.stubPlan.indexFiles
        if(indexFiles)
            msg += "\n        (also copying stub index files: ${indexFiles.join(', ')})\n"
        log.info msg
        if(outputLog instanceof bpipe.OutputLog) {
            ((bpipe.OutputLog)outputLog).buffer(msg)
            ((bpipe.OutputLog)outputLog).flush()
        }
        else
            println msg

        cmd.command = cmd.stubPlan.toScript(cmd.originalCommand)
        cmd.displayCommand = cmd.command

        // Copying stub files needs no secrets, so don't issue any
        cmd.secrets = null

        log.info "Replacing executor $commandExecutor with local executor to copy stub outputs for command $cmd.id"
        this.commandExecutor = new LocalCommandExecutor()

        commandExecutor.start(cfg, cmd, outputLog, errorLog)
    }

    /**
     * Run the beforeStart part of the host hooks. If one fails, the started hooks are
     * completed and the command's resources are released, as it will not run.
     */
    @CompileStatic
    private void startHostHooks(Command cmd) {
        if(hostHooks == null)
            return

        try {
            hostHooks.beforeStart(cmd)
        }
        catch(PipelineError e) {
            hostHooks.afterComplete(cmd, 1, errorLog)
            releaseAll()
            throw e
        }
    }

    /**
     * Throw an exception indicating the pipeline is aborting due to user initiated break
     */
    @CompileStatic
    private void triggerBreak(Command cmd, Map cfg) {
        String msg = command.branch.name ? "Stage $command.name in branch $command.branch.name would execute:\n\n        $cmd.displayCommand" : "Stage $command.name would execute:\n\n        $cmd.displayCommand"

        // Append container / conda environment info if configured
        if(cfg.containsKey('container') && cfg.get('container')) {
            msg += "\n\n        Will execute in container: " + cfg.get('container')
        }
        if(cfg.containsKey('conda_env') && cfg.get('conda_env') != null) {
            msg += "\n        in conda environment: " + cfg.get('conda_env')
        }
        if(cfg.containsKey('uv_env') && cfg.get('uv_env') != null) {
            msg += "\n        in uv environment: " + cfg.get('uv_env')
        }
        if(cfg.containsKey('uv_project') && cfg.get('uv_project') != null) {
            msg += "\n        in uv project: " + cfg.get('uv_project')
        }
        // The configured environment is not part of the command text (see JobEnvironment),
        // so show which variables would be set. Names only: values may be long or sensitive.
        if(cmd.env) {
            msg += "\n        with environment variables: " + cmd.env.keySet().join(', ')
        }
        // Secrets are not issued in test mode: only their names are known
        if(cmd.secrets) {
            msg += "\n        with secrets: " + cmd.secrets.join(', ')
        }
        if(cmd.stubPlan != null) {
            msg += "\n\n        (outputs would be copied from stub directory ${cmd.stubPlan.stubDirs.join(', ')} instead)"
            if(cmd.stubPlan.indexFiles)
                msg += "\n        (with index files: ${cmd.stubPlan.indexFiles.join(', ')})"
        }

        this.releaseAll()
        if(commandExecutor instanceof LocalCommandExecutor)
            throw new bpipe.PipelineTestAbort(msg)
        else {
            throw new bpipe.PipelineTestAbort("$msg\n\n                using $commandExecutor with config " + Utils.sanitiseConfig(cfg))
        }
    }

    /**
     * Substitute the lazy variables in the command and initialise the 
     * execution statistics.
     */
    @CompileStatic
    private void prepareCommand(Command cmd) {
        
        runProcessors(cmd)

        if(command.@cfg.beforeRun != null) {
            ((Closure)command.@cfg.beforeRun)(cmd.@cfg)
        }
        
        createOutputDirectories(cmd)

        command.allocated = true
        command.createTimeMs = System.currentTimeMillis()
    }
    
    @CompileStatic
    private createOutputDirectories(Command cmd) {
        List<Path> dirs = cmd.outputs.collect { it.toPath().parent }
        for(Path dir in dirs) {
            if(dir != null)
                Files.createDirectories(dir)
        }
    }

    private runProcessors(Command cmd) {

        if(cmd.layers == null) // not persisted, so absent on a command that was reloaded
            cmd.layers = new CommandLayers()

        // Processors that complete the command text as the user sees it
        List<CommandProcessor> textProcessors = [
            new EnvironmentVariableSetter(commandExecutor), 
            new SecretsResolver(commandExecutor),
            new CondaEnvContainerWrapper(),
            new UvEnvWrapper(),
            new MemoryLimitReplacer(), 
            new ThreadAllocationReplacer(),
            new StorageResolver(commandExecutor),
        ]

        // Processors that change where and how the command runs, mostly via layers
        List<CommandProcessor> processors = [
            new StagingProcessor(commandExecutor),
        ]
        
        String containerType = ((Map)cmd.processedConfig.container)?.type
        log.info "Container type for command $cmd.id in stage $cmd.name is $containerType based on config $cmd.configName"
        if(containerType) {
            if(containerType == "docker") {
                log.info "Configuring command with docker shell wrapper for command $cmd.id"
                processors << new DockerContainerWrapper(commandExecutor)
            }
            else
            if(containerType == "singularity") {
                log.info "Configuring command with singularity shell wrapper for command $cmd.id"
                processors << new SingularityContainerWrapper()
            }
            else 
                throw new IllegalArgumentException("Unknown container type $containerType configured")
        }
        
        for(CommandProcessor processor in textProcessors) {
            processor.transform(cmd, resources)
        }

        cmd.displayCommand = cmd.command

        for(CommandProcessor processor in processors) {
            processor.transform(cmd, resources)
        }

        // Hooks contributed by processors are rendered around the final command text
        if(!cmd.layers.isEmpty()) {
            cmd.command = cmd.layers.render(cmd.command)
            log.info "Rendered layers of command $cmd.id:\n$cmd.command"
        }

        hostHooks = cmd.layers.hostHooks
    }
    
  
    /**
     * Wait for the delegate pipeline to stop, release concurrency permits
     * that were allocated to it, then complete the host hooks.
     * 
     * @return  the exit code of the command, as possibly changed by the host hooks
     */
    @Override
    int waitFor() {
        if(deferred) {
            doStart(cfg,this.command)
        }
        
        int exitCode
        try {
            exitCode = waitWithReschedule()
        }
        finally {
            // The job deletes its secrets file when it starts, but may never have started
            JobSecrets.deleteFor(this.command)

            log.info "Releasing ${resources.size()} resources"
            releaseAll()
            log.info "Released ${resources.size()} resources"
        }

        // Not reached if waiting failed: the command may still be running
        if(hostHooks != null && hostHooks.started > 0)
            exitCode = hostHooks.afterComplete(command, exitCode, errorLog)

        return exitCode
    }
    
    int waitWithReschedule() {
        
        log.info "Waiting for command to complete before releasing ${resources.size()} resources"
        while(true) {
            
            int result = commandExecutor.waitFor()
            
            // rescheduledExecutor being set is a flag to indicate the underlying job 
            // has been rescheduled
            if((result != 0) && rescheduledExecutor) { 
                
                reschedule()
                    
                // In the case of rescheduling, re-execute this loop with the new executor
                continue
            }
            return result
        }
    }
    
    void reschedule() {
        
        log.info "Job $command.id has been rescheduled"
        
        this.commandExecutor = rescheduledExecutor
        this.command.executor = rescheduledExecutor
        commandExecutor.start(this.cfg, this.command, outputLog, errorLog)
        this.command.save()
        this.rescheduleResult = RescheduleResult.SUCCEEDED
        this.rescheduledExecutor = null
    }
    
    final static long RESCHEDULE_JOB_TIMEOUT = 30000
    
    public RescheduleResult reschedule(CommandExecutor newExecutor) {
        this.rescheduledExecutor = newExecutor
        this.stop()
        bpipe.Utils.waitWithTimeout(RESCHEDULE_JOB_TIMEOUT) {
            this.rescheduleResult != null
        }.ok {
            this.rescheduleResult
        }.timeout {
           log.warning "Attempt to reschedule job timed out after "
           RescheduleResult.FAILED 
        }
    }
    
    void releaseAll() {
        try {
            bpipe.Pipeline.currentRuntimePipeline.get().isIdle = true
        }
        catch(Exception e) {
            log.severe "Unable to set pipeline to idle after releasing resources"
        }
        
        resources.reverse().each { resource ->
            try {
                Concurrency.instance.release(resource)
            }
            catch(Throwable t) {
                log.warning("Error reported while releasing $resource.amount $resource.key : " + t.toString())
            }
        }
    }
    
    String status() {
        String result = commandExecutor.status()
        try {
            command.status = bpipe.CommandStatus.valueOf(result)
            command.save()
        }
        catch(Exception e) {
            log.warning("Failed to update command status " + command)
        }
        return result   
    }
    
    void setJobName(String name) {
        if(this.commandExecutor.respondsTo("setJobName")) {
            log.info "Setting job name"
            this.commandExecutor.setJobName(cmd.name)
        } 
    }
    
    @Override
    void stop() {
        try {
            releaseAll()
        }
        catch(Throwable t) {
            // Stop can be called from outside the Bpipe instance that is actually running the
            // pipeline, so that will probably generate this error
            log.warning("Error reported while releasing resources $resources : " + t.toString())
        }
        this.commandExecutor.stop()
    }
    
    String statusMessage() {
        this.commandExecutor.statusMessage()
    }
    
    @Override
    void cleanup() {
        this.commandExecutor.cleanup()
    }
    
    static synchronized void enterDevLoop(Map cfg, Command cmd) {
        throw new PipelineDevRetry("Dev retry for $cmd.name")
    }

	@Override
	public Semaphore getLaunchLock() {
		return this.commandExecutor.getLaunchLock()
	}

	@Override
	public String localPath(String storageName) {
		return this.commandExecutor.localPath(storageName)
	}

	@Override
	public void mountStorage(StorageLayer storage) {
		this.commandExecutor.mountStorage(storage)
	}

	@Override
	public List<String> getIgnorableOutputs() {
		return this.commandExecutor.getIgnorableOutputs()
	}
}
