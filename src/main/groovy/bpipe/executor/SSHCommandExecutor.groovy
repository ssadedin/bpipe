package bpipe.executor

import java.nio.file.Path
import java.util.concurrent.Semaphore

import bpipe.Command
import bpipe.CommandStatus
import bpipe.Config
import bpipe.ExecutedProcess
import bpipe.ForwardHost
import bpipe.PipelineError
import bpipe.PipelineFile
import bpipe.Runner
import bpipe.Utils
import bpipe.storage.StorageLayer
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * An executor that runs commands by ssh'ing to a remote server to run them.
 * 
 * A number of assumptions are made, the key being that the remote server has access
 * to a shared file system with the source host that includes the working directory
 * in which Bpipe is running and all the pipeline files are stored.
 * 
 * @author simon.sadedin
 */
@Log
class SSHCommandExecutor implements CommandExecutor, ForwardHost {
    
    /**
     * Id to distinguish separate pipelines
     */
    String pipelineId
    
    /**
     * The command executed by the executor
     */
    String commandId 
    
    /**
     * The exit code for the command run by this executor, if any
     */
    Integer exitCode = null

    /**
     * The command executed, but only if it was started already
     */
    transient Command command

    /**
     * The command that was launched
     */
    String runningCommand

    /**
     * if a command is executing on the remote instance, its process id is stored here
     */
    String processId

    /**
     * The SSH user that should be used for executing commands
     */
    String user 

    /**
     * The public DNS hostname of the instance, once acquired
     */
    String hostname
    
    /**
     * Directory in which the command is running (on remote server)
     */
    String workingDirectory

    /**
     * Set to true after the command is observed to be finished
     */
    boolean finished = false
    
    /**
     * Cached arguments to be supplied to SSH for specifying key pair to use
     */
    protected List<String> keypairArgs

    @Override
    public void start(Map inputCfg, Command cmd, Appendable outputLog, Appendable errorLog) {
        
        this.pipelineId = Config.config.pid
        
        this.commandId = cmd.id
        this.command = cmd
        this.runningCommand = command.command
        this.command.save()
        
        // Inherit any default ssh_executor settings
        if(!cmd.processedConfig.containsKey('ssh_executor')) {
            cmd.processedConfig.ssh_executor
        }
        
        inputCfg.ssh_executor = (inputCfg.ssh_executor?:[:]) + (cmd.processedConfig.ssh_executor?:[:]) + (Config.userConfig.ssh_executor?:[:])
        
        this.user = cmd.processedConfig.ssh_executor?.user
        this.hostname = cmd.processedConfig.ssh_executor?.hostname
        
        if(!user)
            throw new PipelineError("user property must be specified for ssh_executor for command $cmd.name")
        
        if(!hostname)
            throw new PipelineError("hostname property must be specified for ssh_executor for command $cmd.name")

        File jobDir = this.getJobDir()
        
        String commandWorkDir = Runner.runDirectory
        
        // When files are mirrored to the cloud instance, the working directory should be the
        // same as the local host
        if(command.processedConfig.getOrDefault('transfer',false)) {
            commandWorkDir = Runner.runDirectory
        }
        
        if(command.processedConfig.containsKey('workingDirectory')) {
            commandWorkDir = command.processedConfig.workingDirectory
        }
        this.workingDirectory = commandWorkDir
        
        log.info "Working directory for command $command.id is $commandWorkDir"
        
        this.transferFiles(cmd.processedConfig, cmd.inputs)
        
        List<String> shell = command.shell ?: ['bash']

        File cmdFile = new File(jobDir, "cmd.sh")

        // Environment configured for the command: written to job.env on the remote host
        // (and locally, as a record) and loaded at the start of the command's shell.
        // Secrets likewise go to secrets.env, but are only ever in the private launch script
        // (see JobSecrets), never in cmd.sh or the log.
        File remoteJobDir = new File(exitFile).absoluteFile.parentFile
        String remoteEnvFile = new File(remoteJobDir, JobEnvironment.FILE_NAME).path
        String remoteSecretsFile = new File(remoteJobDir, JobSecrets.FILE_NAME).path
        String onMissing = "echo 1 > ${JobEnvironment.shellQuote(exitFile)}; exit 1"
        JobEnvironment.write(jobDir, command)
        String envWriter = JobEnvironment.remoteWriter(command, remoteEnvFile)
        String envLoader = envWriter ? JobEnvironment.loader(command, remoteEnvFile, onMissing) : ''
        String secretsWriter = JobSecrets.remoteWriter(command, remoteSecretsFile)
        String secretsLoader = secretsWriter ? JobSecrets.loader(command, remoteSecretsFile, onMissing) : ''

        String cmdHead = 
        """
            mkdir -p ${remoteJobDir.path}

            cd $commandWorkDir || { echo "Unable to change to expected working directory: $commandWorkDir > /dev/stderr"; exit 1; }

            echo \$\$ | tee ${getPipelineTmpDir()}/$command.id
        """.stripIndent() +
            envWriter

        String cmdTail =
        """
            nohup ${shell.join(' ')} <<'BPIPEEOF' > ${remoteOutputPath} 2> ${remoteErrorPath} &
        """.stripIndent() +
            envLoader +
            secretsLoader +
            command.command.stripIndent() +
        """
            echo \$? > ${exitFile}

            BPIPEEOF
        """.stripIndent()
        
        String cmdText = cmdHead + cmdTail

        // sudo mkdir -p $commandWorkDir && sudo chown \$USER $commandWorkDir
        
        cmdFile.text = cmdText
        
        log.info "Executing SSH wrapper command:\n\n=====\n$cmdText\n=======\n"
        
        this.keypairArgs = cmd.processedConfig.ssh_executor?.keypair ? ["-i", inputCfg.ssh_executor?.keypair] : []
        
        List sshCommand = ["ssh","-oStrictHostKeyChecking=no", *keypairArgs, this.user + '@' + this.hostname,"bash"]
        
        log.info "Launching command saved in $cmdFile using: " + sshCommand.join(' ')
        
        File launchFile = secretsWriter ? JobSecrets.launchScript(jobDir, cmdHead + secretsWriter + cmdTail) : cmdFile
        try {
            ExecutedProcess proc = Utils.executeCommand([:], sshCommand) {
                redirectInput(launchFile)
            }

            log.info "Prcess launched, waiting for process id"

            waitForProcessIdInOutput(proc)
        }
        finally {
            if(launchFile != cmdFile)
                JobSecrets.deleteQuietly(launchFile)
        }
       
        this.reconnect(outputLog, errorLog)        
    }

    @CompileStatic
    public int waitFor() {
        
        while(true) {
            CommandStatus status = this.status()
            
            if(this.command != null) { // defensively, command is transient so will not be there if deserialised
                this.command.status = status
            }
            
            if(status == CommandStatus.COMPLETE) { 
                
                this.stopForwarding()

                return exitCode
            }
                
            Thread.sleep(5000)
        }
    }
   
    @CompileStatic
    public String status() {
        
        if(finished) 
            return CommandStatus.COMPLETE
        else
        if(processId == null) {
            return CommandStatus.WAITING
        }
        else
        if(processId != null) {
            return probeStatus()
        }
        else
            assert false // I think this shouldn't happen
    }
    
    /**
     * Probe the remote host over ssh to find out whether the command has written its exit file.
     * <p>
     * Synchronized so that concurrent callers of {@link #status()} cannot both observe 
     * completion and both run {@link #cleanup()}. See {@link ProbeHealth} for how failures
     * to contact the host are treated.
     */
    @CompileStatic
    private synchronized String probeStatus() {
        
        if(finished) // another thread may have completed us while we waited for the lock
            return CommandStatus.COMPLETE
        
        log.info "Checking Exit code for ${commandId} using exit file $exitFile"
        
        ProbeHealth health = probeHealth()
        ProbeHealth.Verdict verdict
        try {
            String absExitFilePath = "$workingDirectory/$exitFile"
            // TODO: decide whether to hoist ssh function from AWS executor, or inline it
            ExecutedProcess probe = ssh("date > /tmp/${commandId}.bpipecheck ;  if [ -e ${absExitFilePath} ]; then exit \$(head -n 1 ${absExitFilePath}); fi; exit ${ProbeHealth.STILL_RUNNING_EXIT_CODE};", 
                execOptions: [throwOnError:false, out: System.out, err: new StringBuilder(), timeout: 10000]
            )
            verdict = health.interpret(probe)
        }
        catch(Exception e) {
            verdict = health.interpret(null, e)
        }
        
        log.info "Probe of command $commandId on $hostname: $verdict"
        
        if(verdict.state == ProbeHealth.State.RUNNING) {
            if(verdict.message && health.consecutiveFailures == 1)
                System.err.println "WARNING: unable to contact $hostname to check on command $commandId: will keep trying ($verdict.message)"
            return CommandStatus.RUNNING
        }
        
        if(verdict.state == ProbeHealth.State.EXITED) {
            this.exitCode = verdict.exitCode
            log.info "Probe of $this returned exit code $exitCode"
        }
        else {
            String msg = "Unable to contact $hostname for command $commandId: treating command as failed. $verdict.message"
            log.severe msg
            System.err.println "ERROR: $msg"
            this.exitCode = -1
        }
        
        this.finished = true
        cleanup()
        return CommandStatus.COMPLETE
    }
    
    /**
     * Tracks contact with the host across status probes: see {@link ProbeHealth}
     */
    protected transient ProbeHealth probeHealthTracker
    
    /**
     * Created lazily since the tracker is transient. Not named as a getter so that it 
     * does not appear as a property.
     */
    @CompileStatic
    private synchronized ProbeHealth probeHealth() {
        if(probeHealthTracker == null)
            probeHealthTracker = ProbeHealth.fromConfig(command?.rawProcessedConfig)
        return probeHealthTracker
    }
    
    @CompileStatic
    public ExecutedProcess ssh(Map options=[:], String cmd, Closure builder=null) {
        
        assert hostname != null && hostname != ""
        
        List sshOptions = []
        if(options?.timeout)
            sshOptions.add("-oConnectTimeout=10")

        if(options.verbose) {
            sshOptions.add("-vvv")
        }
        
        if(keypairArgs)
            sshOptions.addAll(keypairArgs)
        
        List<String> sshCommand = ["ssh","-oStrictHostKeyChecking=no", *sshOptions, user + '@' +hostname,cmd]*.toString()
        
        Map execOptions = [:]
        if(options.commandTimeout)
            execOptions.timeout = options.commandTimeout
           
        if(options.execOptions) {
            execOptions += (Map)options.execOptions
        } 

        return Utils.executeCommand((List<Object>)sshCommand, throwOnError: true, *:execOptions)
    }
    
    @CompileStatic
    void transferFiles(Map config, List<PipelineFile> files) {
       
        if(!config.getOrDefault('transfer', false))
            return
            
        Date now = new Date()
            
        files.forEach {
            println "$now TRANSFER: $it"
        }
            
        this.transferTo(files)

        now = new Date()
        
        println "$now: TRANSFER COMPLETE (${files.size()} files)"
    }
    
    String createDirectoriesPrefix = ""
    

    @CompileStatic
    public void transferTo(List<PipelineFile> fileList) {

        assert hostname != null && hostname != ""
        
        Map<String,List<PipelineFile>> dirGroups = fileList.groupBy { it.toPath().toFile().absoluteFile.parentFile.absolutePath }
        
        List<String> outputDirs = (List<String>)command.outputs.groupBy {  PipelineFile output ->
            Path outputPath = output.toPath()
            outputPath.toAbsolutePath().parent.toString()
        }*.key
        
        List<String> allDirs = (dirGroups*.key + outputDirs).unique()
        
        log.info "Creating directories on $hostname : ${dirGroups*.key}"
        ssh("$createDirectoriesPrefix mkdir -p " + allDirs.join(' ') + " && $createDirectoriesPrefix chmod uga+rwx " + allDirs.join(' ') )
        
        dirGroups.each { dir, dirFiles ->
            log.info "Transfer $dirFiles to $hostname ..."
            List sshCommand = ["rsync", "-r", "-e", "ssh -oStrictHostKeyChecking=no ${keypairArgs?.join(' ')?:''}", *dirFiles*.toString(), user + '@' +hostname+':'+dir]*.toString()
            Utils.executeCommand((List<Object>)sshCommand, throwOnError: true)        
        }
    }
    
    @CompileStatic
    public void transferFrom(Map config, List<PipelineFile> fileList) {
        assert hostname != null && hostname != ""
        
        Map<String,List<PipelineFile>> dirGroups = fileList.groupBy { it.toPath().toAbsolutePath().parent.toString() }

        dirGroups.each { dir, dirFiles ->
            log.info "Transfer $dirFiles from $hostname ..."
            dirFiles.each { 
                def fileExpr = "$user@$hostname:$dir/$it.name"
                log.info("Transfer $fileExpr")
                List sshCommand = ["scp","-oStrictHostKeyChecking=no", *keypairArgs, fileExpr, dir]*.toString()
                Utils.executeCommand((List<Object>)sshCommand, throwOnError: true)        
            }
        }
    }

    @Override
    public void stop() {
    }
    
    boolean transferredFrom

    @Override
    void cleanup() {
        
        if(!command?.processedConfig)
            return
        if(!command.processedConfig.getOrDefault('transfer', false))
            return
         if(transferredFrom)
             return
             
        log.info("Command $command.id on $hostname complete, transferring outputs $command.outputs back")
        if(exitCode == 0) {
            this.transferFrom(command.processedConfig, command.outputs)
            this.transferredFrom = true
        }
    }

    @Override
    public Semaphore getLaunchLock() {
        // TODO Auto-generated method stub
        return null;
    }

    @Override
    public String localPath(String storageName) {
        // TODO Auto-generated method stub
        return null;
    }

    @Override
    public void mountStorage(StorageLayer storage) {
        // TODO Auto-generated method stub
        
    }

    @Override
    public String statusMessage() {
        return "${runningCommand?:'pending command'} running via SSH instance on $hostname" + (probeHealthTracker?.statusSuffix ?: '');
    }

    @Override
    public List<String> getIgnorableOutputs() {
        return null;
    }

    @CompileStatic
    File getJobDir() {
        String jobDir = ".bpipe/commandtmp/$commandId"
		File jobDirFile = new File(jobDir)
        if(!jobDirFile.exists())
		    jobDirFile.mkdirs() 
        return jobDirFile
    }
    
    @CompileStatic
    File getPipelineTmpDir() {
        return this.getJobDir()
    }
    
    @CompileStatic
    String getExitFile() {
       new File(getJobDir(), "${commandId}.exit").path
    }
    
    @CompileStatic
    String getRemoteOutputPath() {
       new File(getJobDir(), "${commandId}.out").path
    }
    
    @CompileStatic
    String getRemoteErrorPath() {
       new File(getJobDir(), "${commandId}.err").path
    }
    
    @CompileStatic
    private void waitForProcessIdInOutput(final ExecutedProcess proc) {
        while(true) {
            log.info "Waiting for process id for command $commandId"
            if(!proc.out.toString().isEmpty()) {
                Thread.sleep(100)
                this.processId = proc.out.toString().trim().toInteger()
                log.info "Observed remote process id $processId for command $commandId"
                break
            }
            Thread.sleep(500)
        }
    }
    
    public void reconnect(Appendable outputLog, Appendable errorLog) {
        
        File jobDir = this.getJobDir()
        
        File stdOut = new File(jobDir,"cmd.out")
        File stdErr = new File(jobDir,"cmd.err")
        
        [
            [ remote: remoteOutputPath,  local: stdOut, logger: outputLog ],
            [ remote: remoteErrorPath,  local: stdErr, logger: errorLog ],
        ].each { conn ->
            
            List<String> sshCommand = ["ssh","-oStrictHostKeyChecking=no", *keypairArgs, user + '@' +hostname, "cd $workingDirectory && tail -f -n 0 -c +${conn.local.length()} -n 1 ${conn.remote}"]*.toString()

            log.info "Connecting logs to $conn.local via ${sshCommand.join(' ')}"
            ProcessBuilder pb = new ProcessBuilder(sshCommand)
            pb.redirectOutput(conn.local)
              .redirectError(conn.local)

            def logsProcess = pb.start()
            forward(conn.local, conn.logger) 
        }
    }
     
 }
