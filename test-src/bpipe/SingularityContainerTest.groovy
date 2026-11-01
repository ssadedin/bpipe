package bpipe

import static org.junit.Assert.*

import org.junit.Before
import org.junit.Test

import bpipe.processors.SingularityContainerWrapper

class SingularityContainerTest {
    
    static {
        System.setProperty('bpipe.home', new File('.').absolutePath)
    }
    
    SingularityContainerWrapper scw = new SingularityContainerWrapper()
    
    Command command = new Command(command:'echo "hello world"')
    
    Map config = [
        container: [ 
            type:'singularity', 
            image:'my_test_image',
            execOptions: '--nv'
        ]
    ]
        
    @Before
    void setup() {
        Config.config.script = 'test.groovy'
    }

    /**
     * @return  the words of the shell that launches the container
     */
    List<String> launchWords() {
        return scw.launchCommand([]).tokenize(' ')
    }

    @Test
    public void 'containerised shell contains essential components'() {
        
        command.rawProcessedConfig = config
        scw.transform(command, [])
        
        assert command.shell == null
        List<String> shell = launchWords()

        assert shell[0] == 'singularity'
        assert shell.findIndexOf { it == '-B' }  > 0
        def execIndex = shell.findIndexOf { it == 'exec' }
        assert shell[execIndex+1] == '--nv'
        assert shell[-3] == 'my_test_image'
    }

    @Test
    public void 'storage is bound using container run command'() {
        
        Config.userConfig = [ filesystems : [
            teststorage: [ type: 'bind', base: '/tmp/foo']
        ]]
        
        command.rawProcessedConfig = config + [container:config.container+[storage:'teststorage']]
        scw.transform(command, [])
        
        assert command.shell == null
        List<String> shell = launchWords()

        assert shell[0] == 'singularity'
        assert shell.findIndexOf { it == '-B' }  > 0
        def execIndex = shell.findIndexOf { it == 'exec' }
        assert shell[execIndex+1] == '--nv'
        assert shell[-3] == 'my_test_image'
        
        def binds = shell.findIndexValues { it == '-B' }.collect { shell[it+1] }
        assert binds.size() == 2
        assert binds.findIndexOf { it == '/tmp/foo' } >= 0
        assert binds.contains('/tmp/foo')
        
    }

    @Test
    public void 'storage is bound to configured container path'() {
        
        Config.userConfig = [ filesystems : [
            mappedstorage: [ type: 'bind', base: '/tmp/foo', container_path: '/refs']
        ]]
        
        command.rawProcessedConfig = config + [container:config.container+[storage:'mappedstorage']]
        scw.transform(command, [])
        
        List<String> shell = launchWords()
        def binds = shell.findIndexValues { it == '-B' }.collect { shell[it+1] }
        assert binds.size() == 2
        assert binds.contains('/tmp/foo:/refs')
    }
}
