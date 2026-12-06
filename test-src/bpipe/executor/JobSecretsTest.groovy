package bpipe.executor

import static org.junit.Assert.*

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

import org.junit.After
import org.junit.Before
import org.junit.Test

import bpipe.Command
import bpipe.PipelineError
import bpipe.secrets.SecretManager

/**
 * Tests for {@link JobSecrets}: secrets are written privately, loaded into the command's
 * environment exactly, and the file is gone once the command has started.
 */
class JobSecretsTest {

    File dir

    File secretsDir

    @Before
    void setUp() {
        dir = Files.createTempDirectory('jobsecretstest').toFile()
        secretsDir = new File(dir, 'secretsrc')
        secretsDir.mkdirs()
    }

    @After
    void tearDown() {
        SecretManager.instance = null
        dir.deleteDir()
    }

    /**
     * Define file secrets with the given contents and return a command requiring all of them
     */
    Command commandWithSecrets(Map<String,String> secretContents, Map<String,String> env = null) {
        Map defs = [:]
        secretContents.each { name, text ->
            File f = new File(secretsDir, "${name}.env")
            f.setText(text, 'UTF-8')
            defs[name] = [type: 'file', path: f.absolutePath]
        }
        SecretManager.instance = new SecretManager(defs)
        Command cmd = new Command(id: '7', name: 'secret_stage', command: 'true', env: env, secrets: secretContents.keySet() as List)
        cmd.rawProcessedConfig = [:]
        return cmd
    }

    @Test
    void writesPrivateFile() {
        Command cmd = commandWithSecrets([tok: 'TOKEN=abc'])
        File f = JobSecrets.write(new File(dir, 'job'), cmd)
        assertEquals(JobSecrets.FILE_NAME, f.name)
        assertEquals('rw-------', PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
        List<String> lines = f.readLines()
        assertTrue(lines.any { it.startsWith('# secret tok: TOKEN, expires never') })
        assertEquals('TOKEN=abc', lines[-1])
        // Header comments never include values
        assertFalse(lines.findAll { it.startsWith('#') }.any { it.contains('abc') })
    }

    @Test
    void noSecretsWritesNothing() {
        Command cmd = new Command(id: '7', name: 'x', command: 'true')
        assertNull(JobSecrets.write(dir, cmd))
        assertEquals('', JobSecrets.remoteWriter(cmd, '/x/secrets.env'))
        assertFalse(new File(dir, JobSecrets.FILE_NAME).exists())
    }

    @Test
    void loaderExportsValuesAndDeletesFile() {
        Map<String,String> awkward = JobEnvironmentTest.AWKWARD
        String text = awkward.collect { k, v -> "$k=$v" }.join('\n')
        Command cmd = commandWithSecrets([tok: text])
        File jobDir = new File(dir, 'job')
        for(List<String> shell in [['sh'], ['bash', '-e']]) {
            // Each run consumes the file, so write it again
            String script = JobEnvironment.scriptWithLoader(jobDir, cmd, JobEnvironmentTest.dumpScript(awkward.keySet()) +
                "if [ -e '${new File(jobDir, JobSecrets.FILE_NAME)}' ]; then echo STILL_THERE >&2; fi\n")
            Map result = run(shell, script)
            assertEquals(result.err, 0, result.exit)
            assertEquals(awkward, JobEnvironmentTest.parseDump(result.out))
            assertFalse(result.err.contains('STILL_THERE'))
            assertFalse(new File(jobDir, JobSecrets.FILE_NAME).exists())
        }
    }

    @Test
    void secretOverridesEnv() {
        Command cmd = commandWithSecrets([tok: 'SHARED=from_secret\nTOKEN=t'], [SHARED: 'from_env', PLAIN: 'p'])
        String script = JobEnvironment.scriptWithLoader(new File(dir, 'job'), cmd, 'printf "%s|%s|%s" "$SHARED" "$PLAIN" "$TOKEN"\n')
        assertEquals('from_secret|p|t', run(['sh'], script).out)
    }

    @Test
    void secondRunFailsClearlyAfterFileConsumed() {
        // Simulates a scheduler re-running the same job script
        Command cmd = commandWithSecrets([tok: 'TOKEN=t'])
        File script = new File(dir, 'job.sh')
        script.text = JobEnvironment.scriptWithLoader(new File(dir, 'job'), cmd, 'echo RAN\n')
        assertEquals('RAN', run(['sh'], script.text).out.trim())
        Map second = run(['sh'], script.text)
        assertEquals(1, second.exit)
        assertFalse(second.out.contains('RAN'))
        assertTrue(second.err, second.err.contains('secrets file for this command is missing'))
    }

    @Test
    void twoSecretsCombine() {
        Command cmd = commandWithSecrets([a: 'A=1', b: 'B=2'])
        String script = JobEnvironment.scriptWithLoader(new File(dir, 'job'), cmd, 'printf "%s%s" "$A" "$B"\n')
        assertEquals('12', run(['sh'], script).out)
    }

    @Test(expected=PipelineError)
    void twoSecretsSettingSameVariableIsAnError() {
        Command cmd = commandWithSecrets([a: 'X=1', b: 'X=2'])
        JobSecrets.write(dir, cmd)
    }

    @Test
    void invalidValuesAreRejectedWithoutRevealingThem() {
        Command cmd = commandWithSecrets([a: '1BAD=hunter2'])
        try {
            JobSecrets.write(dir, cmd)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message.contains('secret a'))
            assertFalse(e.message.contains('hunter2'))
        }
    }

    @Test
    void remoteWriterCreatesPrivateFileThatLoaderConsumes() {
        Command cmd = commandWithSecrets([tok: "TOKEN=it's \$secret"])
        String remotePath = new File(dir, 'remote/sub/secrets.env').absolutePath
        String writer = JobSecrets.remoteWriter(cmd, remotePath)
        // Run with a permissive umask: the file must still be private
        Map result = run(['bash'], 'umask 022\n' + writer + "stat -c %a '$remotePath'\n" +
                                   JobSecrets.loader(remotePath) + 'printf "%s" "$TOKEN"\n')
        assertEquals(result.err, 0, result.exit)
        assertEquals("600\nit's \$secret", result.out)
        assertFalse(new File(remotePath).exists())
    }

    @Test
    void launchScriptIsPrivateAndDeletable() {
        File f = JobSecrets.launchScript(dir, 'echo hi\n')
        assertEquals('rw-------', PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
        JobSecrets.deleteQuietly(f)
        assertFalse(f.exists())
        JobSecrets.deleteQuietly(f) // no error if already gone
    }

    @Test
    void rewritingReplacesExistingFile() {
        Command cmd = commandWithSecrets([tok: 'TOKEN=one'])
        File jobDir = new File(dir, 'job')
        JobSecrets.write(jobDir, cmd)
        new File(secretsDir, 'tok.env').text = 'TOKEN=two'
        File f = JobSecrets.write(jobDir, cmd)
        assertEquals('TOKEN=two', f.readLines()[-1])
        assertEquals('rw-------', PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
    }

    Map run(List<String> shell, String script) {
        File scriptFile = new File(dir, 'script.sh')
        scriptFile.setText(script, 'UTF-8')
        Process p = new ProcessBuilder(shell + [scriptFile.absolutePath]).start()
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        ByteArrayOutputStream err = new ByteArrayOutputStream()
        p.waitForProcessOutput(out, err)
        return [exit: p.waitFor(), out: out.toString('UTF-8'), err: err.toString('UTF-8')]
    }
}
