package bpipe.executor

import static org.junit.Assert.*

import java.nio.file.Files

import org.junit.Before
import org.junit.After
import org.junit.Test

import bpipe.Command
import bpipe.PipelineError
import bpipe.PooledExecutor

/**
 * Tests for {@link JobEnvironment}. The round trip tests run the generated shell code in
 * real shells, since the point of the class is that values arrive in the command's
 * environment exactly as configured.
 */
class JobEnvironmentTest {

    File dir

    /**
     * Values chosen to break naive quoting / parsing
     */
    static final Map<String,String> AWKWARD = [
        SIMPLE: 'hello',
        SPACES: 'hello world  with   spaces',
        SINGLE: "it's got 'single' quotes",
        DOUBLE: 'say "hi"',
        DOLLAR: '$HOME and ${PATH} and $(echo nope) and `echo nope`',
        EQUALS: 'a=b=c',
        BACKSLASH: 'C:\\temp\\new \\n not a newline',
        TRAILING: 'trailing spaces   ',
        LEADING: '   leading spaces',
        EMPTY: '',
        HASH: '#not a comment',
        GLOB: '*.txt ?',
        UNICODE: 'naïve – ✓',
        SEMI: 'a; exit 3; b',
    ]

    @Before
    void setUp() {
        dir = Files.createTempDirectory('jobenvtest').toFile()
    }

    @After
    void tearDown() {
        dir.deleteDir()
    }

    Command command(Map<String,String> env) {
        new Command(id: '42', name: 'test_stage', command: 'true', env: env)
    }

    @Test
    void fromConfigConvertsAndOrders() {
        Map result = JobEnvironment.fromConfig('cmd', [B: 2, A: 'x', C: null, D: true])
        assertEquals(['B','A','C','D'], result.keySet() as List)
        assertEquals([B:'2', A:'x', C:'', D:'true'], result)
    }

    @Test
    void fromConfigEmpty() {
        assertEquals([:], JobEnvironment.fromConfig('cmd', null))
        assertEquals([:], JobEnvironment.fromConfig('cmd', false))
        assertEquals([:], JobEnvironment.fromConfig('cmd', [:]))
    }

    @Test(expected=PipelineError)
    void fromConfigRejectsNonMap() {
        JobEnvironment.fromConfig('cmd', 'FOO=bar')
    }

    @Test
    void rejectsInvalidNames() {
        for(String name in ['1ABC', 'A-B', 'A B', '', 'A=B', 'Ä']) {
            try {
                JobEnvironment.fromConfig('cmd', [(name): 'x'])
                fail("Expected name '$name' to be rejected")
            }
            catch(PipelineError e) {
                assertTrue(e.message.contains('not valid'))
            }
        }
    }

    @Test
    void rejectsLineBreaks() {
        for(String value in ['a\nb', 'a\rb', 'a\u0000b']) {
            try {
                JobEnvironment.fromConfig('cmd', [FOO: value])
                fail("Expected value to be rejected")
            }
            catch(PipelineError e) {
                assertTrue(e.message.contains('FOO'))
            }
        }
    }

    @Test
    void renderUsesEnvFileFormat() {
        String text = JobEnvironment.render(command([A:'1', B:'x y', C:'p=q']), [A:'1', B:'x y', C:'p=q'])
        List<String> lines = text.readLines()
        assertTrue(lines[0].startsWith('#'))
        assertTrue(lines[1].startsWith('#'))
        assertEquals(['A=1', 'B=x y', 'C=p=q'], lines[2..-1])
    }

    @Test
    void writeSkipsEmptyEnvironment() {
        assertNull(JobEnvironment.write(dir, command(null)))
        assertNull(JobEnvironment.write(dir, command([:])))
        assertFalse(new File(dir, JobEnvironment.FILE_NAME).exists())
        assertEquals('echo hi', JobEnvironment.scriptWithLoader(dir, command(null), 'echo hi'))
    }

    @Test
    void loaderRoundTripSh() {
        assertRoundTrip('sh')
    }

    @Test
    void loaderRoundTripBash() {
        assertRoundTrip('bash')
    }

    @Test
    void loaderRoundTripBashErrexit() {
        // Several executors run the generated script with 'bash -e'
        assertRoundTrip('bash', ['-e'])
    }

    @Test
    void loaderWorksWithAwkwardPath() {
        File awkwardDir = new File(dir, "it's a \$dir")
        Command cmd = command([FOO: 'bar'])
        String script = JobEnvironment.scriptWithLoader(awkwardDir, cmd, 'printf "%s" "$FOO"\n')
        assertEquals('bar', run('sh', [], script).out)
    }

    @Test
    void missingFileFails() {
        Map result = run('sh', [], JobEnvironment.loader(new File(dir, 'nope.env').absolutePath) + 'echo SHOULD_NOT_RUN\n')
        assertEquals(1, result.exit)
        assertFalse(result.out.contains('SHOULD_NOT_RUN'))
        assertTrue(result.err.contains('missing'))
    }

    @Test
    void missingFileRunsCustomAction() {
        File exitFile = new File(dir, 'cmd.exit')
        String loader = JobEnvironment.loader(new File(dir, 'nope.env').absolutePath, "echo 1 > '$exitFile.absolutePath'; exit 1")
        Map result = run('bash', [], loader + 'echo SHOULD_NOT_RUN\n')
        assertEquals(1, result.exit)
        assertEquals('1', exitFile.text.trim())
    }

    @Test
    void loaderIgnoresCommentsAndBlankLines() {
        File f = new File(dir, 'manual.env')
        f.text = '# comment\n\nA=1\n#B=2\nC=3' // note: no trailing newline on last line
        Map result = run('sh', [], JobEnvironment.loader(f.absolutePath) + 'echo "A=$A B=${B-unset} C=$C"\n')
        assertEquals('A=1 B=unset C=3', result.out.trim())
    }

    @Test
    void loaderDoesNotLeakItsVariable() {
        Command cmd = command([FOO: 'bar'])
        String script = JobEnvironment.scriptWithLoader(dir, cmd, 'echo "[${__bpipe_env_line-unset}]"\n')
        assertEquals('[unset]', run('sh', [], script).out.trim())
    }

    @Test
    void remoteWriterRoundTrip() {
        // Simulates what the SSH / cloud executors do: write the file from a here-document,
        // then load it
        Command cmd = command(AWKWARD)
        String remotePath = new File(dir, 'remote/sub/job.env').absolutePath
        String script = JobEnvironment.remoteWriter(cmd, remotePath) +
                        JobEnvironment.loader(remotePath) +
                        dumpScript(AWKWARD.keySet())
        Map result = run('bash', [], script)
        assertEquals(result.err, 0, result.exit)
        assertEquals(AWKWARD, parseDump(result.out))
        assertEquals(JobEnvironment.render(cmd, AWKWARD), new File(remotePath).text)
    }

    @Test
    void remoteWriterEmpty() {
        assertEquals('', JobEnvironment.remoteWriter(command(null), '/x/job.env'))
    }

    @Test
    void inlineExportsRoundTrip() {
        String script = JobEnvironment.inlineExports(AWKWARD) + dumpScript(AWKWARD.keySet())
        Map result = run('sh', [], script)
        assertEquals(result.err, 0, result.exit)
        assertEquals(AWKWARD, parseDump(result.out))
    }

    @Test
    void supportsEnvFile() {
        assertTrue(JobEnvironment.supportsEnvFile(new LocalCommandExecutor()))
        File script = new File(dir, 'custom.sh')
        script.text = 'true'
        assertTrue(JobEnvironment.supportsEnvFile(new CustomCommandExecutor(script)))
        assertFalse(JobEnvironment.supportsEnvFile(new PooledExecutor()))
        assertFalse(JobEnvironment.supportsEnvFile(null))

        // The remaining executors can't be constructed outside a running pipeline (scripts
        // to locate, mixins), so check they are covered by the instanceof list by class
        for(Class c in [SlurmCommandExecutor, TorqueCommandExecutor, PbsproCommandExecutor])
            assertTrue(CustomCommandExecutor.isAssignableFrom(c))
        for(Class c in [AWSEC2CommandExecutor, GoogleCloudCommandExecutor])
            assertTrue(CloudExecutor.isAssignableFrom(c))
    }

    void assertRoundTrip(String shell, List<String> args = []) {
        Command cmd = command(AWKWARD)
        String script = JobEnvironment.scriptWithLoader(dir, cmd, dumpScript(AWKWARD.keySet()))
        Map result = run(shell, args, script)
        assertEquals(result.err, 0, result.exit)
        assertEquals(AWKWARD, parseDump(result.out))

        // Variables must be exported, ie: visible to child processes, not just the shell
        Map child = run(shell, args, JobEnvironment.loader(new File(dir, JobEnvironment.FILE_NAME).absolutePath) +
                                     "$shell -c 'printf \"%s\" \"\$SPACES\"'\n")
        assertEquals(AWKWARD.SPACES, child.out)
    }

    /**
     * Shell code printing each variable as NAME, then value, NUL separated, so that any
     * value can be recovered exactly
     */
    static String dumpScript(Collection<String> names) {
        names.collect { "printf '%s\\0%s\\0' '$it' \"\$$it\"" }.join('\n') + '\n'
    }

    static Map<String,String> parseDump(String out) {
        List<String> parts = out.split('\u0000', -1) as List
        Map result = [:]
        for(int i=0; i+1<parts.size(); i+=2)
            result[parts[i]] = parts[i+1]
        return result
    }

    Map run(String shell, List<String> args, String script) {
        File scriptFile = new File(dir, 'script.sh')
        scriptFile.setText(script, 'UTF-8')
        ProcessBuilder pb = new ProcessBuilder([shell] + args + [scriptFile.absolutePath])
        pb.environment().remove('SIMPLE')
        Process p = pb.start()
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        ByteArrayOutputStream err = new ByteArrayOutputStream()
        p.waitForProcessOutput(out, err)
        return [exit: p.waitFor(), out: out.toString('UTF-8'), err: err.toString('UTF-8')]
    }
}
