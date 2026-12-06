package bpipe.processors

import bpipe.Command
import bpipe.CommandProcessor
import bpipe.ResourceUnit
import bpipe.executor.CommandExecutor
import bpipe.executor.JobEnvironment
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Resolves the <code>env</code> configuration for a command into {@link Command#env}.
 * <p>
 * This processor no longer edits the command text for executors that support an env file:
 * those executors write <code>job.env</code> and load it from the script they generate
 * (see {@link JobEnvironment}). For any other executor (eg: pooled executors) the previous
 * behaviour is kept, prepending (now correctly quoted) <code>export</code> statements to the
 * command, so that those executors do not lose their environment.
 */
@Log
@CompileStatic
class EnvironmentVariableSetter implements CommandProcessor {

    /**
     * The executor that will run the command, which determines how the environment
     * is delivered. May be null, in which case the inline fallback is used.
     */
    final CommandExecutor executor

    EnvironmentVariableSetter(CommandExecutor executor) {
        this.executor = executor
    }

    @Override
    public void transform(Command command, List<ResourceUnit> resources) {

        Map<String,String> env = JobEnvironment.fromConfig(command.name, command.processedConfig.getOrDefault('env', null))
        if(!env) {
            command.env = null
            return
        }

        command.env = env

        if(JobEnvironment.supportsEnvFile(executor)) {
            log.info "Command $command.id will receive ${env.size()} environment variables via ${JobEnvironment.FILE_NAME} (executor ${executor.class.simpleName})"
        }
        else {
            log.info "Executor ${executor?.class?.simpleName} for command $command.id does not support ${JobEnvironment.FILE_NAME}: setting environment inline"
            command.command = JobEnvironment.inlineExports(env) + command.command
        }
    }
}
