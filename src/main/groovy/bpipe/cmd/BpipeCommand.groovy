package bpipe.cmd

import bpipe.BpipeArchive
import bpipe.BpipeResource
import bpipe.BpipeDB
import bpipe.Runner
import bpipe.Utils;
import bpipe.agent.PipelineInfo
import groovy.transform.CompileStatic;
import groovy.util.logging.Log;;

@CompileStatic
@Log
abstract class BpipeCommand {
    
    String commandLine
    
    List<String> args = []
    
    CliBuilder cli = new CliBuilder()
    
    OptionAccessor opts  
    
    String dir
    
    String bpipeHome = bpipe.Runner.BPIPE_HOME 
    
    BpipeCommand(String commandLine, List<String> args) {
        this.commandLine = commandLine
        this.args = args
    }
    
    /**
     * The stream to which output should be written
     */
    Writer out
    
    @CompileStatic
    void run(PrintStream out) {
        Runner.readUserConfig()
        PrintWriter writer = new PrintWriter(out, true)
        try {
            this.run(writer)
        }
        catch(IllegalArgumentException exArg) {
            System.err.println("One or more arguments was incorrect: please check the options and try again")
            cli.usage()
        }
        finally {
            writer.flush()
        }
    }
    
    abstract void run(Writer out);
    
    void shellExecute(String exe, String directory) {
        
        File commandTmp = BpipeDB.getFile("commandtmp")
        // Write the command to tmp directory
        if(!commandTmp.exists())
            commandTmp.mkdirs()
        
        String command = this.bpipeHome + "/bin/$exe $commandLine"
        if(args) {
            command = "$command " + args.collect { "'" + it + "'" }.join(" ")
        }
        
        File tmpFile = new File(commandTmp, Utils.sha1(command) + ".sh")
        log.info("Executing command [$command] via temp file $tmpFile in directory $directory")
        
        tmpFile.text = command + "\n"
        
        tmpFile.setExecutable(true)
        String chmodText = """chmod u+rx $tmpFile.absolutePath""".execute().text
        log.info "Chmod output: $chmodText"
        
        Process p =
            new ProcessBuilder("bash", "-c", tmpFile.absolutePath)
                                .directory(new File(directory))
                                .start()
                                
        String output                                
        Utils.withStreams(p) {
            p.waitForProcessOutput(out, out)
            int exitValue = p.waitFor()
            if(exitValue != 0) {
                throw new Exception("Failed to start command:\n\n$command\n\nOutput: " + out.toString()) 
            }
            output = out.toString().trim()
            log.info "Executed command with output: " + output
        }
    }
    
    OptionAccessor parse(String usage, @DelegatesTo(CliBuilder) Closure builder) {
        cli = new CliBuilder(usage:usage)
        builder.delegate = cli
        builder()
        opts = cli.parse(args) 
        if(!opts) {
            System.exit(1)
        }
        return opts
    }
    
    
    @CompileStatic
    OptionAccessor parse() {
        opts = cli.parse(args) 
        if(!opts) {
            System.exit(1)
        }
        return opts
    }
    
    /**
     * Returns the PID of the currently running Bpipe in the local directory, 
     * or -1 if no pipeline is found to be running.
     * @return
     */
    @CompileStatic
    String getLastLocalPID() {
        BpipeResource pidFile = BpipeArchive.resource(".bpipe/run.pid")
        if(!pidFile.exists()) {
            return "-1"
        }
        
        // Find the pid of the running Bpipe instance
        String pid = pidFile.text.trim() 
        return pid
    }
    
    BpipeResource getLastResultFile() {
        String pid = getLastLocalPID()
        getResultFile(pid)
    }
    
    BpipeResource getResultFile(String pid) {
        BpipeResource resultFile = BpipeArchive.resource(".bpipe/results/${pid}.xml")
        if(!resultFile.exists()) {
            out.println """
                Error: no result file exists for the run requested.
                
                This may indicate that the Bpipe process was terminated in an unexpected manner, or that the pipeline is still running.
            """
            System.exit(1)
        }
        return resultFile
    }
    
    boolean isRunning(String pid=null) {
        
        if(BpipeArchive.isArchived())
            return false
        
        if(pid == null)
            pid = getLastLocalPID()
        
        String processInfo = "ps -f -p $pid".execute().text
        if(processInfo.contains("bpipe.Runner"))
            return true
        else
            return false
    }
}
