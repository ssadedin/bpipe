package bpipe.processors

import bpipe.Command
import bpipe.CommandProcessor
import bpipe.PipelineError
import bpipe.ResourceUnit
import bpipe.executor.CommandExecutor
import bpipe.executor.JobEnvironment
import bpipe.secrets.SecretManager
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Resolves the <code>secrets</code> setting for a command into {@link Command#secrets}: the
 * names of the secrets it requires, checked against the <code>secrets</code> section of
 * <code>bpipe.config</code>.
 * <p>
 * Nothing is issued here: the executor issues the secrets when it submits the job (see
 * {@link bpipe.executor.JobSecrets}), so that this processor can run in test mode, and so
 * that values are as fresh as possible.
 * <p>
 * Secrets are only delivered through a file, never in the command text, so an executor
 * that does not support env files (eg: pooled executors) is an error rather than falling
 * back as {@link EnvironmentVariableSetter} does.
 */
@Log
@CompileStatic
class SecretsResolver implements CommandProcessor {

    final CommandExecutor executor

    SecretsResolver(CommandExecutor executor) {
        this.executor = executor
    }

    @Override
    public void transform(Command command, List<ResourceUnit> resources) {
        Object secretsCfg = command.processedConfig.getOrDefault('secrets', null)
        if(!secretsCfg) {
            command.secrets = null
            return
        }

        List<String> names = SecretManager.instance.resolveNames(command.name, secretsCfg)
        if(!names) {
            command.secrets = null
            return
        }

        if(!JobEnvironment.supportsEnvFile(executor))
            throw new PipelineError(
                "Command $command.name requires secrets (${names.join(', ')}), but the executor it runs with " +
                "(${executor?.class?.simpleName}) does not support delivering them. Secrets can be used with the local, " +
                "torque, slurm, pbspro, sge, lsf, custom, ssh and cloud executors, but not with pooled executors.")

        log.info "Command $command.id will receive secrets ${names.join(', ')} via ${bpipe.executor.JobSecrets.FILE_NAME}"
        command.secrets = names
    }
}
