package bpipe.secrets

import static org.junit.Assert.*

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

import org.junit.After
import org.junit.Before
import org.junit.Test

import bpipe.Command
import bpipe.PipelineError

class SecretManagerTest {

    File dir

    @Before
    void setUp() {
        dir = Files.createTempDirectory('secretmgrtest').toFile()
    }

    @After
    void tearDown() {
        dir.deleteDir()
    }

    File secretFile(String text) {
        File f = new File(dir, 'token.env')
        f.text = text
        Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString('rw-------'))
        return f
    }

    @Test
    void definitionsFromConfig() {
        ConfigObject cfg = new ConfigSlurper().parse('''
            secrets {
                tok { type = "file"; path = "/x"; lifetime_buffer = "0:30:00" }
            }
            stages { s { secrets = ["tok"] } }
        ''')
        Map defs = SecretManager.definitionsFromConfig(cfg)
        assertEquals(['tok'], defs.keySet() as List)
        assertEquals('file', defs.tok.type)
        assertFalse(defs.tok instanceof ConfigObject)
        assertEquals([:], SecretManager.definitionsFromConfig(new ConfigSlurper().parse('x = 1')))
    }

    @Test
    void resolveNames() {
        SecretManager m = new SecretManager([a: [type:'file', path:'/x'], b: [type:'file', path:'/y']])
        assertEquals(['a'], m.resolveNames('cmd', 'a'))
        assertEquals(['a','b'], m.resolveNames('cmd', ['a','b','a']))
        assertEquals([], m.resolveNames('cmd', null))
        assertEquals([], m.resolveNames('cmd', []))
        try {
            m.resolveNames('cmd', ['a', 'nope'])
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message.contains("'nope'"))
            assertTrue(e.message.contains('a, b'))
        }
    }

    @Test
    void validateReferences() {
        File f = secretFile('A=1')
        ConfigObject cfg = new ConfigSlurper().parse("""
            secrets { tok { type = "file"; path = "${f.absolutePath}" } }
            stages { s1 { secrets = ["tok"] } }
            commands { c1 { secrets = ["tok"] } }
        """)
        SecretManager m = new SecretManager(SecretManager.definitionsFromConfig(cfg))
        m.validateReferences(cfg) // no error

        cfg = new ConfigSlurper().parse("""
            secrets { tok { type = "file"; path = "${f.absolutePath}" } }
            stages { s1 { secrets = ["tok"] } }
            commands { c1 { secrets = ["missing"] } }
        """)
        m = new SecretManager(SecretManager.definitionsFromConfig(cfg))
        try {
            m.validateReferences(cfg)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message.contains('commands.c1'))
        }
    }

    @Test
    void badTypes() {
        for(Map definition in [[path:'/x'], [type:'nonexistent'], [type:'com.example.Missing'], [type:'file']]) {
            try {
                new SecretManager([s: definition]).get('s')
                fail("Expected $definition to fail")
            }
            catch(PipelineError e) {
                // expected
            }
        }
    }

    @Test
    void requiredTime() {
        SecretManager m = new SecretManager([a: [type:'file', path:'/x'], b: [type:'file', path:'/x', default_walltime: '3:00:00']])
        assertEquals(2 * 3600 * 1000L, m.requiredMs('a', [walltime: '2:00:00']))
        assertEquals(2 * 3600 * 1000L, m.requiredMs('b', [walltime: '2:00:00']))
        assertEquals(3 * 3600 * 1000L, m.requiredMs('b', [:]))
        assertEquals(SecretManager.DEFAULT_WALLTIME_MS, m.requiredMs('a', [:]))
        try {
            m.requiredMs('a', [walltime: 'soon'])
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message.contains('walltime'))
        }
    }

    @Test
    void issueForCommand() {
        File f = secretFile('# comment\nTOKEN=abc=def\n\nOTHER= spaced ')
        SecretManager m = new SecretManager([tok: [type:'file', path: f.absolutePath]])
        Command cmd = new Command(id: '1', name: 'test', command: 'true', secrets: ['tok'])
        cmd.rawProcessedConfig = [:]
        Map<String,SecretLease> leases = m.issue(cmd)
        assertEquals([TOKEN: 'abc=def', OTHER: ' spaced '], leases.tok.values)
        assertNull(leases.tok.expiresAt)

        // File is re-read: changes are picked up
        f.text = 'TOKEN=changed'
        assertEquals([TOKEN: 'changed'], m.issue(cmd).tok.values)
    }

    @Test
    void fileProviderErrorsDoNotRevealValues() {
        File f = secretFile('TOKEN=ok\nthisisthesecretvalue\n')
        FileSecretProvider p = new FileSecretProvider()
        p.configure('tok', [path: f.absolutePath])
        try {
            p.issue(0)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message.contains('Line 2'))
            assertFalse(e.message.contains('thisisthesecretvalue'))
        }

        p.configure('tok', [path: new File(dir, 'missing').absolutePath])
        try { p.issue(0); fail() } catch(PipelineError e) { assertTrue(e.message.contains('does not exist')) }
    }

    @Test
    void fileProviderExpandsHome() {
        FileSecretProvider p = new FileSecretProvider()
        p.configure('tok', [path: '~/x.env'])
        assertEquals(new File(System.getProperty('user.home'), 'x.env').absolutePath, p.file.path)
    }
}
