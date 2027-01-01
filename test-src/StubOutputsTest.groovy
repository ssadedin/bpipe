package bpipe

import static org.junit.Assert.*

import java.util.regex.Pattern

import org.junit.After
import org.junit.Before
import org.junit.Test

import bpipe.storage.LocalPipelineFile

class StubOutputsTest {

    // Stubbing works on paths relative to the run directory, so the
    // test files must live inside it
    File testDir = new File('build/tmp/stub_outputs_test')

    File stubA = new File(testDir, 'stub_a')

    File stubB = new File(testDir, 'stub_b')

    def savedUserConfig

    @Before
    void setUp() {
        savedUserConfig = Config.userConfig
        testDir.deleteDir()
        stubA.mkdirs()
        stubB.mkdirs()
    }

    @After
    void tearDown() {
        Config.userConfig = savedUserConfig
        Config.config.remove('stubDirs')
        testDir.deleteDir()
    }

    /**
     * Create a stub file in the given stub dir for an output at the given path
     * (relative to the run directory)
     */
    void stub(File stubDir, String path, String content='stubbed') {
        File f = new File(stubDir, path)
        f.parentFile.mkdirs()
        f.text = content
    }

    String out(String name) {
        new File(testDir, 'out/' + name).path
    }

    List<PipelineFile> outputs(String... names) {
        names.collect { new LocalPipelineFile(out(it)) }
    }

    @Test
    void testDisabledByDefault() {
        assertFalse StubOutputs.isEnabled()
        assertNull StubOutputs.plan('test', outputs('a.txt'))
    }

    @Test
    void testAllOutputsStubbed() {
        stub(stubA, out('a.txt'))
        stub(stubA, out('b.txt'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', outputs('a.txt', 'b.txt'))
        assertNotNull plan
        assertEquals 2, plan.files.size()
        assertEquals([stubA.canonicalPath], plan.stubDirs)
        assertEquals stubA.canonicalPath, plan.sourceFor(outputs('a.txt')[0])
    }

    @Test
    void testPartiallyStubIsNotPlanned() {
        stub(stubA, out('a.txt'))
        StubOutputs.configure(stubA.path)
        assertNull StubOutputs.plan('test', outputs('a.txt', 'b.txt'))
    }

    @Test
    void testFirstStubDirWins() {
        stub(stubA, out('a.txt'))
        stub(stubB, out('a.txt'))
        stub(stubB, out('b.txt'))
        StubOutputs.configure("$stubA.path,$stubB.path")

        StubPlan plan = StubOutputs.plan('test', outputs('a.txt', 'b.txt'))
        assertEquals stubA.canonicalPath, plan.sourceFor(outputs('a.txt')[0])
        assertEquals stubB.canonicalPath, plan.sourceFor(outputs('b.txt')[0])
    }

    @Test
    void testGlobsAndOutsideRunDirNotStubbed() {
        StubOutputs.configure(stubA.path)
        assertNull StubOutputs.findStub(new LocalPipelineFile(out('*.txt')))
        assertNull StubOutputs.findStub(new LocalPipelineFile('/definitely/not/in/run/dir.txt'))
    }

    @Test(expected=PipelineError)
    void testMissingStubDir() {
        StubOutputs.configure(new File(testDir, 'nope').path)
    }

    @Test
    void testScript() {
        stub(stubA, out("it's.txt"))
        stub(stubA, out('dir/x.txt'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', outputs("it's.txt", 'dir'))
        String script = plan.toScript("echo hello\necho world")

        assertTrue script.contains("#     echo hello\n#     echo world\n")
        assertFalse script.contains('cp -p')

        // Quoting of embedded single quote
        assertTrue script.contains("it'\\''s.txt")

        // Directory outputs copy contents, not the directory itself
        assertTrue script.contains("/dir/.' '")

        // And the script actually works
        File scriptFile = new File(testDir, 'copy.sh')
        scriptFile.text = script
        assertEquals 0, ['bash', scriptFile.path].execute().waitFor()
        assertEquals 'stubbed', new File(out("it's.txt")).text
        assertEquals 'stubbed', new File(out('dir/x.txt')).text
    }

    OutputMetaData stagedFrom(String dir) {
        new OutputMetaData(stagedFrom: dir)
    }

    @Test
    void testStubOutputOutOfDateWhenStubDisabled() {
        List<PipelineFile> o = outputs('a.txt')
        assertEquals 1, StubOutputs.findOutOfDate(o) { stagedFrom(stubA.canonicalPath) }.size()
        assertEquals 0, StubOutputs.findOutOfDate(o) { stagedFrom(null) }.size()
        assertEquals 0, StubOutputs.findOutOfDate(o) { null }.size()
    }

    @Test
    void testRealOutputReplacedWhenFullyStubbed() {
        stub(stubA, out('a.txt'))
        StubOutputs.configure(stubA.path)
        List<PipelineFile> o = outputs('a.txt')
        assertEquals 1, StubOutputs.findOutOfDate(o) { stagedFrom(null) }.size()
        assertEquals 1, StubOutputs.findOutOfDate(o) { stagedFrom(stubB.canonicalPath) }.size()
        assertEquals 0, StubOutputs.findOutOfDate(o) { stagedFrom(stubA.canonicalPath) }.size()
    }

    @Test
    void testRealOutputKeptWhenPartiallyStubbed() {
        stub(stubA, out('a.txt'))
        StubOutputs.configure(stubA.path)
        List<PipelineFile> o = outputs('a.txt', 'b.txt')

        // Real outputs are not replaced, as the command would just run for real again
        assertEquals 0, StubOutputs.findOutOfDate(o) { stagedFrom(null) }.size()

        // But previously stub outputs must still be regenerated
        assertEquals 2, StubOutputs.findOutOfDate(o) { stagedFrom(stubA.canonicalPath) }.size()
    }

    @Test
    void testModifiedStubFileIsOutOfDate() {
        stub(stubA, out('a.txt'))
        new File(out('a.txt')).with { parentFile.mkdirs(); text = 'stubbed' }
        StubOutputs.configure(stubA.path)
        List<PipelineFile> o = outputs('a.txt')

        new File(stubA, out('a.txt')).lastModified = System.currentTimeMillis() - 10000
        assertEquals 0, StubOutputs.findOutOfDate(o) { stagedFrom(stubA.canonicalPath) }.size()

        new File(stubA, out('a.txt')).lastModified = System.currentTimeMillis() + 10000
        assertEquals 1, StubOutputs.findOutOfDate(o) { stagedFrom(stubA.canonicalPath) }.size()
    }

    String canon(String name) {
        new File(out(name)).canonicalPath
    }

    @Test
    void testIndexesCopiedWithOutput() {
        stub(stubA, out('x.bam'), 'bam')
        stub(stubA, out('x.bam.bai'), 'bai')
        stub(stubA, out('x.csi'), 'csi')
        stub(stubA, out('x.bam.flagstat'))  // not an index: must not be copied
        stub(stubA, out('y.vcf.gz'))
        stub(stubA, out('y.vcf.gz.tbi'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', outputs('x.bam', 'y.vcf.gz'))
        assertNotNull plan

        // Index files are not outputs
        assertEquals 2, plan.files.size()

        assertEquals([canon('x.bam.bai'), canon('x.csi')] as Set, plan.indexes[canon('x.bam')].keySet())
        assertEquals([canon('y.vcf.gz.tbi')], plan.indexes[canon('y.vcf.gz')].keySet() as List)
        assertEquals 3, plan.indexFiles.size()

        String script = plan.toScript('make stuff')

        // Index copied after the file it indexes
        assertTrue script.indexOf("x.bam.bai'") > script.indexOf("x.bam' ")

        File scriptFile = new File(testDir, 'copy.sh')
        scriptFile.text = script
        assertEquals 0, ['bash', scriptFile.path].execute().waitFor()
        assertEquals 'bai', new File(out('x.bam.bai')).text
        assertEquals 'csi', new File(out('x.csi')).text
        assertTrue new File(out('y.vcf.gz.tbi')).exists()
        assertFalse new File(out('x.bam.flagstat')).exists()
    }

    @Test
    void testIndexOnlyFromSameStubDir() {
        stub(stubA, out('x.bam'))
        stub(stubB, out('x.bam.bai'))
        StubOutputs.configure("$stubA.path,$stubB.path")

        StubPlan plan = StubOutputs.plan('test', outputs('x.bam'))
        assertNotNull plan
        assertTrue plan.indexFiles.isEmpty()
    }

    @Test
    void testDeclaredIndexOutputNotDuplicated() {
        stub(stubA, out('x.bam'))
        stub(stubA, out('x.bam.bai'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', outputs('x.bam', 'x.bam.bai'))
        assertEquals 2, plan.files.size()
        assertTrue plan.indexFiles.isEmpty()
        assertEquals 1, plan.toScript('x').readLines().count { it.startsWith('cp ') && it.endsWith("x.bam.bai'") }
    }

    @Test
    void testMissingIndexIsFine() {
        stub(stubA, out('x.bam'))
        StubOutputs.configure(stubA.path)
        StubPlan plan = StubOutputs.plan('test', outputs('x.bam'))
        assertNotNull plan
        assertTrue plan.indexFiles.isEmpty()
    }

    @Test
    void testIndexConfigMergedWithDefaults() {
        Config.userConfig = new ConfigSlurper().parse("""
            stubs {
                indexes = [
                    '.foo': ['.fidx'],
                    bam: [],
                    cram: 'crai2'
                ]
            }
        """)

        Map<String,List<String>> exts = StubOutputs.getIndexExtensions()
        assertEquals(['fidx'], exts.foo)
        assertEquals([], exts.bam)
        assertEquals(['crai2'], exts.cram)
        assertEquals(['tbi', 'csi'], exts['vcf.gz'])

        stub(stubA, out('x.bam'))
        stub(stubA, out('x.bam.bai'))
        stub(stubA, out('z.foo'))
        stub(stubA, out('z.fidx'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', outputs('x.bam', 'z.foo'))
        assertEquals([canon('z.fidx')], plan.indexes.values()*.keySet().flatten())
    }

    @Test(expected=PipelineError)
    void testInvalidIndexConfig() {
        Config.userConfig = new ConfigSlurper().parse("stubs { indexes = ['bai'] }")
        StubOutputs.getIndexExtensions()
    }

    @Test
    void testDirectoryOutputHasNoIndexes() {
        stub(stubA, out('d.bam/x.txt'))
        stub(stubA, out('d.bam.bai'))
        StubOutputs.configure(stubA.path)
        StubPlan plan = StubOutputs.plan('test', outputs('d.bam'))
        assertTrue plan.indexFiles.isEmpty()
    }

    GlobPipelineFile glob(String pattern) {
        new GlobPipelineFile(out(pattern))
    }

    void local(String name, String content='real') {
        new File(out(name)).with { parentFile.mkdirs(); text = content }
    }

    @Test
    void testGlobStubsAllMatchingFiles() {
        stub(stubA, out('a.vcf'))
        stub(stubA, out('b.vcf'))
        stub(stubA, out('c.txt'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', [glob('*.vcf')])
        assertNotNull plan
        assertEquals([canon('a.vcf'), canon('b.vcf')], plan.files.keySet() as List)
        assertEquals stubA.canonicalPath, plan.sourceFor(new LocalPipelineFile(out('a.vcf')))

        // The stub directory must not be modified by looking for matches
        assertFalse new File(stubA, out('x')).exists()
    }

    @Test
    void testGlobWithNoStubMatchesIsNotStubbed() {
        stub(stubA, out('c.txt'))
        StubOutputs.configure(stubA.path)
        assertNull StubOutputs.plan('test', [glob('*.vcf')])

        // A missing directory is not an error, and is not created
        assertNull StubOutputs.plan('test', [new GlobPipelineFile(out('nodir/*.vcf'))])
        assertFalse new File(stubA, out('nodir')).exists()
    }

    @Test
    void testRegexGlob() {
        stub(stubA, out('s1_x.xml'))
        stub(stubA, out('s2_y.xml'))
        stub(stubA, out('sA_z.xml'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', [new GlobPipelineFile(Pattern.compile(out('s[0-9]_.*.xml')))])
        assertEquals([canon('s1_x.xml'), canon('s2_y.xml')], plan.files.keySet() as List)
    }

    @Test
    void testGlobFirstStubDirWithMatchesWinsEntirely() {
        stub(stubB, out('a.vcf'))
        stub(stubB, out('b.vcf'))
        stub(stubA, out('a.vcf'))
        StubOutputs.configure("$stubA.path,$stubB.path")

        StubPlan plan = StubOutputs.plan('test', [glob('*.vcf')])
        assertEquals([canon('a.vcf')], plan.files.keySet() as List)
        assertEquals([stubA.canonicalPath], plan.stubDirs)
    }

    @Test
    void testGlobWithFixedOutputs() {
        stub(stubA, out('a.vcf'))
        StubOutputs.configure(stubA.path)

        // Fixed output not stubbed: partial, not planned
        assertNull StubOutputs.plan('test', outputs('x.csv') + [glob('*.vcf')])

        stub(stubB, out('x.csv'))
        StubOutputs.configure("$stubA.path,$stubB.path")
        StubPlan plan = StubOutputs.plan('test', outputs('x.csv') + [glob('*.vcf')])
        assertEquals([canon('x.csv'), canon('a.vcf')], plan.files.keySet() as List)
        assertEquals stubB.canonicalPath, plan.sources[canon('x.csv')]
    }

    @Test
    void testGlobMatchesGetIndexes() {
        stub(stubA, out('a.bam'))
        stub(stubA, out('a.bam.bai'))
        stub(stubA, out('b.bam'))
        StubOutputs.configure(stubA.path)

        StubPlan plan = StubOutputs.plan('test', [glob('*.bam')])
        assertEquals 2, plan.files.size()
        assertEquals([canon('a.bam.bai')], plan.indexes[canon('a.bam')].keySet() as List)

        // An index matched by the glob itself is an output, not an extra index
        plan = StubOutputs.plan('test', [glob('a.*')])
        assertEquals 2, plan.files.size()
        assertTrue plan.indexFiles.isEmpty()
    }

    @Test
    void testGlobOutOfDate() {
        stub(stubA, out('a.vcf'))
        stub(stubA, out('b.vcf'))
        new File(stubA, out('a.vcf')).lastModified = System.currentTimeMillis() - 10000
        new File(stubA, out('b.vcf')).lastModified = System.currentTimeMillis() - 10000
        StubOutputs.configure(stubA.path)
        List<PipelineFile> o = [glob('*.vcf')]

        Closure<OutputMetaData> fromA = { stagedFrom(stubA.canonicalPath) }

        // Nothing exists locally: both stub matches are out of date
        assertEquals([canon('a.vcf'), canon('b.vcf')], StubOutputs.findOutOfDate(o) { null }*.path)

        // Both copied from stub files: up to date
        local('a.vcf'); local('b.vcf')
        assertEquals 0, StubOutputs.findOutOfDate(o, fromA).size()

        // Real outputs are replaced by stub ones
        assertEquals 2, StubOutputs.findOutOfDate(o) { stagedFrom(null) }.size()

        // A leftover local match with no stub counterpart is ignored while the glob is stubbed
        local('c.vcf')
        assertEquals 0, StubOutputs.findOutOfDate(o, fromA).size()

        // A new stub match is out of date
        stub(stubA, out('d.vcf'))
        assertEquals([canon('d.vcf')], StubOutputs.findOutOfDate(o) { PipelineFile f -> f.path.endsWith('d.vcf') ? null : fromA() }*.path)
    }

    @Test
    void testStubGlobMatchesOutOfDateWhenStubDisabled() {
        local('a.vcf'); local('b.vcf')
        List<PipelineFile> o = [glob('*.vcf')]
        assertEquals([canon('a.vcf')], StubOutputs.findOutOfDate(o) { PipelineFile f ->
            stagedFrom(f.path.endsWith('a.vcf') ? stubA.canonicalPath : null)
        }*.path)
        assertEquals 0, StubOutputs.findOutOfDate(o) { stagedFrom(null) }.size()
    }

    @Test
    void testDirsAndIndexesConfiguredInOneSection() {
        Config.userConfig = new ConfigSlurper().parse("stubs { dirs = ['a', 'b']; indexes = [foo: ['fidx']] }")
        assert StubOutputs.userSettings.dirs == ['a', 'b']
        assert StubOutputs.indexExtensions.foo == ['fidx']

        Config.userConfig = new ConfigSlurper().parse("stubs { indexes = [foo: ['fidx']] }")
        assert !StubOutputs.userSettings.dirs
        assert !Config.userConfig.stubs.containsKey('dirs')
    }

    @Test(expected=PipelineError)
    void testStubsMustBeASection() {
        Config.userConfig = new ConfigSlurper().parse("stubs = ['a']")
        StubOutputs.getUserSettings()
    }
}
