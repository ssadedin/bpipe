/*
 * Copyright (c) 2026 MCRI, authors
 *
 * Permission is hereby granted, free of charge, to any person
 * obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following
 * conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
 * HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
 * WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
 * FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR
 * THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package bpipe.executor

import java.util.regex.Pattern

import bpipe.Command
import bpipe.PipelineError
import bpipe.layers.ContainerBoundary
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Delivers the environment configured for a command (the <code>env { ... }</code> block in
 * <code>bpipe.config</code>) through a per-command file, <code>job.env</code>, rather than by
 * prepending <code>export</code> statements to the user's command text.
 * <p>
 * Why a file: anything Bpipe adds to {@link Command#command} becomes part of "the command"
 * everywhere it is recorded - <code>commandlog.txt</code>, the serialized command in
 * <code>.bpipe/commands</code>, output fingerprints, reports. Keeping the environment out of
 * the command text keeps that record honest, gives a durable per-command record of the
 * environment (the file itself, plus {@link Command#env}), and provides the delivery mechanism
 * that secrets use too (a <code>secrets.env</code> alongside this file: see {@link JobSecrets}).
 * See <code>plans/JOB_ENV_FILE_PLAN.md</code> and <code>plans/SECRETS_PLAN.md</code>.
 * <p>
 * How it is delivered: each supporting executor already writes the user's command into a
 * script it generates (<code>cmd.sh</code> etc.). The executor writes <code>job.env</code> into
 * the job directory and puts {@link #loader(java.lang.String)} at the top of that script. The
 * loader therefore runs in the same shell as the command. If the command runs in a container,
 * that shell is outside it, so the variables are only read there, and then passed into the
 * container (see {@link #containerLoader}).
 * <p>
 * File format: the <code>docker run --env-file</code> format. One <code>KEY=VALUE</code> per
 * line, split at the first <code>=</code>; values are literal (no quoting, no expansion, which
 * matches the single-quoted exports Bpipe generated previously); <code>#</code> lines and blank
 * lines are ignored. Newlines cannot be represented, so values containing them are rejected.
 *
 * @author Simon Sadedin
 */
@Log
@CompileStatic
class JobEnvironment {

    /**
     * Name of the file written into each command's job directory
     */
    public static final String FILE_NAME = 'job.env'

    /**
     * Valid environment variable names. This is the POSIX portable set, and also what
     * the shell's <code>export</code> will accept.
     */
    private static final Pattern VALID_NAME = ~/[A-Za-z_][A-Za-z0-9_]*/

    /**
     * Shell variable used by the loader while reading the file. Deliberately obscure so
     * it cannot collide with anything the user sets; it is unset after loading.
     */
    private static final String LOADER_VAR = '__bpipe_env_line'

    private static final String MISSING_MESSAGE = 'environment file for this command is missing:'

    /**
     * Resolve the <code>env</code> value from a command's processed configuration into an
     * ordered map of validated string values.
     *
     * @param commandName   name of the command, for error messages
     * @param configEnv     the raw <code>env</code> config value (normally a Map: see
     *                      {@link Command#getConfig})
     * @return  ordered map of names to values, empty if nothing is configured
     * @throws PipelineError if the configuration is not a map, or a name or value is invalid
     */
    static Map<String,String> fromConfig(String commandName, Object configEnv) {

        if(configEnv == null || configEnv == false)
            return [:]

        if(!(configEnv instanceof Map))
            throw new PipelineError(
                "env setting in config for $commandName was of type ${configEnv.class.name} but expected a " +
                "block of NAME=value settings. Please check the format in your bpipe.config file.")

        Map<String,String> result = new LinkedHashMap<String,String>()
        ((Map)configEnv).each { Object key, Object value ->
            result[String.valueOf(key)] = value == null ? '' : String.valueOf(value)
        }
        validate(commandName, result)
        return result
    }

    /**
     * Check that every name and value can be represented in the env file format, and
     * exported by a POSIX shell.
     *
     * @throws PipelineError describing the first problem found
     */
    static void validate(String commandName, Map<String,String> env) {
        validate(commandName, env, 'env configuration')
    }

    /**
     * As {@link #validate(java.lang.String, java.util.Map)}, describing where the values came
     * from in messages. Messages never include values, since they may be secret.
     *
     * @param source    eg: "env configuration", "secret my_token"
     */
    static void validate(String commandName, Map<String,String> env, String source) {
        env.each { String key, String value ->
            if(!VALID_NAME.matcher(key).matches())
                throw new PipelineError(
                    "Environment variable name '$key' from $source for command $commandName is not valid. " +
                    "Names may contain only letters, digits and underscores, and may not start with a digit.")

            if(value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0)
                throw new PipelineError(
                    "The value of environment variable $key from $source for command $commandName contains a " +
                    "line break or NUL character. Multi-line values are not supported.")
        }
    }

    /**
     * Render the env file contents (see class comment for the format)
     */
    static String render(Command command, Map<String,String> env) {
        StringBuilder result = new StringBuilder()
        result.append("# Environment for Bpipe command ${command?.id} (${command?.name})\n")
        result.append("# One NAME=value per line; values are literal (docker --env-file format)\n")
        env.each { String key, String value ->
            result.append(key).append('=').append(value).append('\n')
        }
        return result.toString()
    }

    /**
     * Write the env file for the given command into the given directory.
     *
     * @return  the file written, or null if the command has no environment configured
     *          (in which case nothing is written)
     */
    static File write(File dir, Command command) {
        Map<String,String> env = command.env
        if(!env)
            return null

        if(!dir.exists())
            dir.mkdirs()

        File envFile = new File(dir, FILE_NAME)
        envFile.text = render(command, env)
        log.info "Wrote ${env.size()} environment variables for command $command.id to $envFile"
        return envFile
    }

    /**
     * Shell code that loads an env file into the environment of the current shell, exporting
     * every variable. POSIX sh compatible, since generated scripts may be run with
     * <code>sh</code>. Reproduces the docker --env-file semantics exactly: split at the first
     * <code>=</code>, values taken literally, comment and blank lines skipped.
     * <p>
     * A missing file is a hard error: running the command without the environment it was
     * configured with would be worse than failing.
     *
     * @param path  path of the env file as it will be seen by the shell running the loader
     */
    static String loader(String path) {
        return loader(path, 'exit 1')
    }

    /**
     * As {@link #loader(java.lang.String)}, but with custom shell code to run if the file is
     * missing. Executors whose generated script must record an exit code itself (eg: by
     * writing an exit file after the command) use this to make sure that still happens.
     *
     * @param onMissing shell code run (after printing an error) if the file is missing. It
     *                  should end by exiting.
     */
    static String loader(String path, String onMissing) {
        return loader(path, onMissing, MISSING_MESSAGE)
    }

    /**
     * As {@link #loader(java.lang.String, java.lang.String)}, with the message printed if the
     * file is missing.
     *
     * @param missingMessage    message printed (followed by the path) if the file is missing.
     *                          Must not contain double quotes, backslashes, $ or backticks.
     */
    static String loader(String path, String onMissing, String missingMessage) {
        // Note: the path only ever appears single-quoted, so no character in it is interpreted
        String q = shellQuote(path)
        String v = LOADER_VAR
        return """\
            [ -f $q ] || { echo "Bpipe: $missingMessage" $q >&2; $onMissing; }
            while IFS= read -r $v || [ -n "\$$v" ]; do
              case "\$$v" in
                '#'*|'') ;;
                *=*) export "\${$v%%=*}=\${$v#*=}" ;;
              esac
            done < $q
            unset $v
            """.stripIndent()
    }

    /**
     * Shell code that reads an env file in the job shell, for a command that runs in a
     * container. Nothing is exported, so settings meant for the container (eg: PATH, HOME) do
     * not affect the container client. Instead the contents are kept in the (unexported)
     * variable {@link bpipe.layers.ContainerBoundary#ENV_TEXT_VAR}, which the boundary passes to
     * the container's shell on stdin. So the file does not have to be visible in the container,
     * and the values do not appear in its settings (eg: <code>docker inspect</code>) or in the
     * arguments of any process.
     * <p>
     * May be used several times: variables read later override earlier ones.
     */
    private static String containerLoader(String path, String onMissing, String missingMessage) {
        String q = shellQuote(path)
        String v = ContainerBoundary.ENV_TEXT_VAR
        return """\
            [ -f $q ] || { echo "Bpipe: $missingMessage" $q >&2; $onMissing; }
            $v="\${$v:-}\$(sed '/^#/d' $q)
            "
            """.stripIndent()
    }

    /**
     * The loader to use for the given command: see {@link #loader(java.lang.String, java.lang.String)}
     * and {@link #containerLoader}.
     */
    static String loader(Command command, String path, String onMissing='exit 1', String missingMessage=MISSING_MESSAGE) {
        if(command.layers?.boundary != null)
            return containerLoader(path, onMissing, missingMessage)
        return loader(path, onMissing, missingMessage)
    }

    /**
     * Convenience for executors: write the command's environment files into <code>dir</code>
     * and return <code>script</code> with their loaders prepended (see {@link #loaders}), or
     * <code>script</code> unchanged if there is nothing to load.
     *
     * @param dir       job directory to write the env file to
     * @param command   the command (its {@link Command#env} and {@link Command#secrets} are used)
     * @param script    text of the generated script that runs the user's command
     */
    static String scriptWithLoader(File dir, Command command, String script) {
        return loaders(dir, command) + script
    }

    /**
     * Write the files carrying the command's environment into <code>dir</code> and return the
     * shell code that loads them, for executors that run commands from a script on a file
     * system shared with Bpipe:
     * <ol>
     *   <li><code>job.env</code>, from {@link Command#env}</li>
     *   <li><code>secrets.env</code>, if the command requires secrets (see {@link JobSecrets}).
     *       This issues the secrets, and the loader deletes the file once it has been read.
     *       It is loaded second, so a secret overrides an env setting with the same name.</li>
     * </ol>
     *
     * @return  shell code ending in a newline, or an empty string if there is nothing to load
     */
    static String loaders(File dir, Command command) {
        StringBuilder result = new StringBuilder()
        File envFile = write(dir, command)
        if(envFile != null)
            result.append(loader(command, envFile.absolutePath))

        File secretsFile = JobSecrets.write(dir, command)
        if(secretsFile != null)
            result.append(JobSecrets.loader(command, secretsFile.absolutePath))

        return result.toString()
    }

    /**
     * Shell code that creates the env file for a command at <code>remotePath</code> when run
     * on another host, for executors that run commands by streaming a generated script to a
     * remote shell (SSH, cloud). The contents are embedded in a quoted here-document so they
     * are written literally.
     * <p>
     * Validation guarantees no value contains a line break, and every variable line contains
     * <code>=</code>, so no line of the contents can be mistaken for the terminator.
     *
     * @return the shell code, ending in a newline, or an empty string if the command has no
     *         environment configured
     */
    static String remoteWriter(Command command, String remotePath) {
        Map<String,String> env = command.env
        if(!env)
            return ''

        String q = shellQuote(remotePath)
        String dir = shellQuote(new File(remotePath).parent ?: '.')
        return "mkdir -p $dir && cat > $q <<'BPIPE_JOB_ENV_EOF'\n" +
               render(command, env) +
               "BPIPE_JOB_ENV_EOF\n"
    }

    /**
     * Fallback for executors that do not support an env file: shell statements exporting
     * every variable, correctly quoted, to be prepended to the command.
     */
    static String inlineExports(Map<String,String> env) {
        if(!env)
            return ''
        return env.collect { String key, String value -> 'export ' + key + '=' + shellQuote(value) }.join('; ') + '; '
    }

    /**
     * Whether the given executor delivers {@link Command#env} via an env file.
     * <p>
     * This is an explicit list rather than a marker interface because adding an interface
     * to an executor class that does not declare a <code>serialVersionUID</code> (eg:
     * {@link SSHCommandExecutor}) would change its computed id and break loading of
     * previously saved commands. Executors not listed (eg: pooled executors) get
     * {@link #inlineExports}.
     */
    static boolean supportsEnvFile(CommandExecutor executor) {
        return executor instanceof LocalCommandExecutor ||
               executor instanceof CustomCommandExecutor ||  // includes Torque, Slurm, PBS Pro
               executor instanceof SgeCommandExecutor ||
               executor instanceof LsfCommandExecutor ||
               executor instanceof SSHCommandExecutor ||
               executor instanceof CloudExecutor            // AWS EC2, Google Cloud
    }

    /**
     * Quote a value for a POSIX shell using single quotes, so that nothing in it is
     * interpreted.
     */
    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
