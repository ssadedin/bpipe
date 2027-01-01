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

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

import bpipe.Command
import bpipe.PipelineError
import bpipe.secrets.SecretLease
import bpipe.secrets.SecretManager
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Delivers the secrets a command requires (<code>secrets = [...]</code> in its stage or
 * command configuration) through a per-command <code>secrets.env</code> file, using the same
 * format and loading mechanism as <code>job.env</code> (see {@link JobEnvironment}).
 * <p>
 * Differences from <code>job.env</code>, because the values are secret:
 * <ul>
 *   <li>Values are never stored on the {@link Command} (only the secret <i>names</i>, in
 *       {@link Command#secrets}), never logged, and never put in the command text or in the
 *       scripts Bpipe saves.</li>
 *   <li>Secrets are issued when the executor writes the file, at the moment the job is
 *       submitted (not when the command is prepared), so test mode never issues them and a
 *       rescheduled job gets a fresh lease.</li>
 *   <li>The file is created with mode 0600.</li>
 *   <li>The loader deletes the file as soon as it has been read, and Bpipe deletes it again
 *       when the job finishes (in case the job never started). A consequence is that a job
 *       restarted by the scheduler itself (eg: Slurm <code>--requeue</code>) fails with a clear
 *       message, since the file is gone; restarts Bpipe performs write a new file.</li>
 *   <li>For executors that stream a script to a remote host (SSH, cloud), the values travel
 *       in a temporary private copy of the launch script that is deleted as soon as the
 *       process starts; the saved <code>cmd.sh</code> only contains the loader.</li>
 * </ul>
 */
@Log
@CompileStatic
class JobSecrets {

    /**
     * Name of the file written into each command's job directory
     */
    public static final String FILE_NAME = 'secrets.env'

    /**
     * Name of the temporary private launch script used by remote executors
     */
    public static final String LAUNCH_FILE_NAME = 'launch.private.sh'

    private static final String MISSING_MESSAGE =
        'secrets file for this command is missing (it is deleted once read, so a job cannot be restarted outside Bpipe):'

    /**
     * Issue the command's secrets and combine them into one map of environment variables.
     *
     * @return  secret name to lease, empty if the command requires no secrets
     */
    static Map<String,SecretLease> issue(Command command) {
        if(!command.secrets)
            return [:]
        Map<String,SecretLease> leases = SecretManager.instance.issue(command)
        log.info "Issued secrets ${leases.keySet().join(', ')} for command $command.id: ${leases.values().join('; ')}"
        return leases
    }

    /**
     * Combine leases into the variables to set, checking they can be represented in the
     * file and that two secrets do not set the same variable.
     */
    static Map<String,String> values(Command command, Map<String,SecretLease> leases) {
        Map<String,String> result = new LinkedHashMap<String,String>()
        Map<String,String> setBy = [:]
        leases.each { String name, SecretLease lease ->
            JobEnvironment.validate(command.name, lease.values, "secret $name")
            lease.values.each { String key, String value ->
                if(setBy.containsKey(key))
                    throw new PipelineError("Secrets ${setBy[key]} and $name required by command $command.name both set environment variable $key")
                setBy[key] = name
                result[key] = value
            }
        }

        Set<String> overridden = command.env ? command.env.keySet().intersect(result.keySet()) : Collections.<String>emptySet()
        if(overridden)
            log.warning "Secrets for command $command.id ($command.name) override env settings for: ${overridden.join(', ')}"

        return result
    }

    /**
     * Render the secrets file. The header records which secrets were issued and when they
     * expire (but no values), and is skipped by the loader as comments.
     */
    static String render(Command command, Map<String,SecretLease> leases, Map<String,String> values) {
        StringBuilder result = new StringBuilder()
        result.append("# Secrets for Bpipe command ${command.id} (${command.name}): deleted once read\n")
        leases.each { String name, SecretLease lease ->
            result.append("# secret $name: ${lease.values.keySet().join(', ')}, expires ")
                  .append(lease.expiresAt == null ? 'never' : new Date(lease.expiresAt).toInstant().toString())
            if(lease.description)
                result.append(", ${lease.description.replaceAll('[\r\n]', ' ')}")
            result.append('\n')
        }
        values.each { String key, String value ->
            result.append(key).append('=').append(value).append('\n')
        }
        return result.toString()
    }

    /**
     * Issue the command's secrets and write them to <code>dir/secrets.env</code> with mode 0600.
     *
     * @return the file written, or null if the command requires no secrets
     */
    static File write(File dir, Command command) {
        Map<String,SecretLease> leases = issue(command)
        if(!leases)
            return null

        if(!dir.exists())
            dir.mkdirs()

        File secretsFile = new File(dir, FILE_NAME)
        writePrivate(secretsFile, render(command, leases, values(command, leases)))
        log.info "Wrote secrets ${leases.keySet().join(', ')} for command $command.id to $secretsFile"
        return secretsFile
    }

    /**
     * Shell code that loads a secrets file (see {@link JobEnvironment#loader}) and then
     * deletes it.
     */
    static String loader(String path) {
        return loader(path, 'exit 1')
    }

    /**
     * As {@link #loader(java.lang.String)}, with custom shell code to run if the file is
     * missing (see {@link JobEnvironment#loader(java.lang.String, java.lang.String)})
     */
    static String loader(String path, String onMissing) {
        // Failure to delete is not
        // fatal: Bpipe deletes the file again when the job finishes
        return JobEnvironment.loader(path, onMissing, MISSING_MESSAGE) + remover(path)
    }

    /**
     * The loader to use for the given command, which may run in a container (see
     * {@link JobEnvironment#containerLoader})
     */
    static String loader(Command command, String path, String onMissing='exit 1') {
        return JobEnvironment.loader(command, path, onMissing, MISSING_MESSAGE) + remover(path)
    }

    private static String remover(String path) {
        return "rm -f ${JobEnvironment.shellQuote(path)} 2>/dev/null || :\n"
    }

    /**
     * Issue the command's secrets and return shell code that writes them to
     * <code>remotePath</code> with mode 0600 when run on another host (see
     * {@link JobEnvironment#remoteWriter}). The result contains secret values: it must only
     * be sent to the remote host via {@link #launchScript}, never saved or logged.
     *
     * @return the shell code, ending in a newline, or an empty string if the command
     *         requires no secrets
     */
    static String remoteWriter(Command command, String remotePath) {
        Map<String,SecretLease> leases = issue(command)
        if(!leases)
            return ''

        String q = JobEnvironment.shellQuote(remotePath)
        String dir = JobEnvironment.shellQuote(new File(remotePath).parent ?: '.')
        // Validation guarantees every non-comment line contains '=', so no line can match
        // the terminator
        return "mkdir -p $dir && rm -f $q && (umask 077 && cat > $q) <<'BPIPE_SECRETS_EOF'\n" +
               render(command, leases, values(command, leases)) +
               "BPIPE_SECRETS_EOF\n"
    }

    /**
     * Write a script containing secret values, for streaming to a remote shell, to a private
     * (mode 0600) file in the job directory. The caller must delete it once the process
     * reading it has started (see {@link #deleteQuietly}).
     */
    static File launchScript(File jobDir, String text) {
        File launchFile = new File(jobDir, LAUNCH_FILE_NAME)
        writePrivate(launchFile, text)
        return launchFile
    }

    /**
     * Delete the local secrets file for the command, if it still exists (ie: the job never
     * started, or could not delete it itself).
     */
    static void deleteFor(Command command) {
        if(command?.id == null || !command.secrets)
            return
        File jobDir = new File(".bpipe/commandtmp/${command.id}")
        deleteQuietly(new File(jobDir, FILE_NAME))
        deleteQuietly(new File(jobDir, LAUNCH_FILE_NAME))
    }

    static void deleteQuietly(File file) {
        try {
            if(file != null && Files.deleteIfExists(file.toPath()))
                log.info "Deleted secrets file $file"
        }
        catch(Exception e) {
            log.warning "Unable to delete secrets file $file: $e"
        }
    }

    /**
     * Write a file that only the owner can read, creating it with those permissions so
     * that it is never readable by others, even briefly
     */
    static void writePrivate(File file, String text) {
        Path path = file.toPath()
        Files.deleteIfExists(path)
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
        }
        catch(UnsupportedOperationException e) {
            // Not a POSIX file system
            Files.createFile(path)
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
        Files.write(path, text.getBytes(StandardCharsets.UTF_8))
    }
}
