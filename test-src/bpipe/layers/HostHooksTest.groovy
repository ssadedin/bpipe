package bpipe.layers

import bpipe.Command
import bpipe.PipelineError

import org.junit.Before
import org.junit.Test

class HostHooksTest {

    static List<String> events = []

    /**
     * Records calls in {@link #events}; optionally fails or changes the exit status
     */
    static class RecordingHook extends HostHook {
        String name
        boolean failBefore = false
        boolean failAfter = false
        Integer exitCodeAfter = null
        int calls = 0

        void beforeStart(Command command) {
            ++calls
            events << "before $name".toString()
            if(failBefore)
                throw new IllegalStateException("$name could not upload")
        }

        int afterComplete(Command command, int exitCode) {
            ++calls
            events << "after $name $exitCode".toString()
            if(failAfter)
                throw new IllegalStateException("$name could not download")
            return exitCodeAfter != null ? exitCodeAfter : exitCode
        }
    }

    Command command = new Command(id: '12', command: 'echo hi')

    @Before
    void setUp() {
        events.clear()
    }

    HostHooks hooks(RecordingHook... hooks) {
        HostHooks result = new HostHooks()
        hooks.each { result.add(it) }
        return result
    }

    @Test
    void 'hooks start in order and complete in reverse order'() {
        HostHooks h = hooks(new RecordingHook(name: 'a'), new RecordingHook(name: 'b'))
        h.beforeStart(command)
        assert h.started == 2
        assert h.afterComplete(command, 0, null) == 0
        assert events == ['before a', 'before b', 'after b 0', 'after a 0']
    }

    @Test
    void 'exit status passes through the hooks and may be changed'() {
        HostHooks h = hooks(new RecordingHook(name: 'a'), new RecordingHook(name: 'b', exitCodeAfter: 4))
        h.beforeStart(command)
        assert h.afterComplete(command, 0, null) == 4
        assert events[-2..-1] == ['after b 0', 'after a 4']
    }

    @Test
    void 'a failing beforeStart stops later hooks starting and names the hook'() {
        HostHooks h = hooks(new RecordingHook(name: 'a'), new RecordingHook(name: 'b', failBefore: true), new RecordingHook(name: 'c'))
        try {
            h.beforeStart(command)
            assert false : 'expected the hook failure to be thrown'
        }
        catch(PipelineError e) {
            assert e.message == 'Command 12 could not be started because b failed: b could not upload'
        }

        // The failed hook is completed too, so it can clean up
        assert h.started == 2
        h.afterComplete(command, 1, null)
        assert events == ['before a', 'before b', 'after b 1', 'after a 1']
    }

    @Test
    void 'a failing afterComplete fails the command and later hooks still complete'() {
        StringBuilder err = new StringBuilder()
        HostHooks h = hooks(new RecordingHook(name: 'a'), new RecordingHook(name: 'b', failAfter: true))
        h.beforeStart(command)
        assert h.afterComplete(command, 0, err) == 1
        assert events[-2..-1] == ['after b 0', 'after a 1']
        assert err.toString() == 'ERROR: b failed after command 12: b could not download\n'
    }

    @Test
    void 'a failing afterComplete keeps an existing failure status'() {
        HostHooks h = hooks(new RecordingHook(name: 'a', failAfter: true))
        h.beforeStart(command)
        assert h.afterComplete(command, 3, new StringBuilder()) == 3
    }

    @Test
    void 'hooks are completed only once'() {
        RecordingHook a = new RecordingHook(name: 'a')
        HostHooks h = hooks(a)
        h.beforeStart(command)
        h.afterComplete(command, 0, null)
        assert h.started == 0
        assert h.afterComplete(command, 2, null) == 2
        assert a.calls == 2
    }

    @Test
    void 'hooks and their progress survive serialization'() {
        HostHooks h = hooks(new RecordingHook(name: 'a'), new RecordingHook(name: 'b'))
        h.beforeStart(command)

        ByteArrayOutputStream bytes = new ByteArrayOutputStream()
        new ObjectOutputStream(bytes).withStream { it.writeObject(h) }
        HostHooks restored = (HostHooks)new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())).readObject()

        assert restored.started == 2
        assert restored.hooks*.name == ['a', 'b']
        assert ((RecordingHook)restored.hooks[0]).calls == 1
        restored.afterComplete(command, 0, null)
        assert events[-2..-1] == ['after b 0', 'after a 0']
    }

    @Test
    void 'host hooks do not change the rendered command'() {
        CommandLayers layers = new CommandLayers()
        assert layers.hostHooks == null
        layers.addHostHook(new RecordingHook(name: 'a'))
        assert layers.isEmpty()
        assert layers.render('echo hi') == 'echo hi'
        assert layers.hostHooks.hooks*.name == ['a']
    }
}
