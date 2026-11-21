package bpipe.executor

import java.util.concurrent.Semaphore

import bpipe.Branch
import bpipe.Command
import bpipe.Pipeline
import bpipe.PipelineError
import bpipe.PipelineTestAbort
import bpipe.Runner
import bpipe.layers.HostHook
import bpipe.storage.StorageLayer

import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Tests that {@link ThrottledDelegatingCommandExecutor} runs host hooks around the
 * delegate executor's start and wait, including for a command resumed from its saved state.
 */
class ThrottledDelegatingHostHookTest {

    static List<String> events = []

    static class FakeExecutor implements CommandExecutor {
        public static final long serialVersionUID = 0L
        int exitCode = 0
        boolean failStart = false

        void start(Map cfg, Command cmd, Appendable outputLog, Appendable errorLog) {
            events << 'start'
            if(failStart)
                throw new IllegalStateException('submission failed')
        }
        String status() { 'COMPLETE' }
        int waitFor() { events << 'wait'; return exitCode }
        void stop() {}
        void cleanup() {}
        Semaphore getLaunchLock() { null }
        String localPath(String storageName) { null }
        void mountStorage(StorageLayer storage) {}
        String statusMessage() { '' }
        List<String> getIgnorableOutputs() { [] }
    }

    static class RecordingHook extends HostHook {
        String name = 'recorder'
        boolean failBefore = false
        Integer exitCodeAfter = null
        String commandSeenBefore

        void beforeStart(Command command) {
            events << 'before'
            commandSeenBefore = command.command
            if(failBefore)
                throw new IllegalStateException('upload failed')
        }

        int afterComplete(Command command, int exitCode) {
            events << "after $exitCode".toString()
            return exitCodeAfter != null ? exitCodeAfter : exitCode
        }
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder()

    @Before
    void setUp() {
        events.clear()
        Pipeline.currentRuntimePipeline.set(new Pipeline())
    }

    @After
    void tearDown() {
        Runner.testMode = false
    }

    Command command(RecordingHook hook, FakeExecutor fake) {
        Command cmd = new Command(id: '21', name: 'align', command: 'echo hi', branch: new Branch(name: ''), dir: tmp.root)
        cmd.setRawProcessedConfig([:])
        if(hook != null)
            cmd.layers.addHostHook(hook)
        cmd.executor = new ThrottledDelegatingCommandExecutor(fake, [:])
        return cmd
    }

    @Test
    void 'host hooks run before start and after the command completes'() {
        RecordingHook hook = new RecordingHook()
        Command cmd = command(hook, new FakeExecutor(exitCode: 0))
        cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
        assert events == ['before', 'start']
        assert hook.commandSeenBefore == 'echo hi'

        assert cmd.executor.waitFor() == 0
        assert events == ['before', 'start', 'wait', 'after 0']
    }

    @Test
    void 'deferred commands run host hooks when waited for'() {
        Command cmd = command(new RecordingHook(), new FakeExecutor(exitCode: 2))
        ((ThrottledDelegatingCommandExecutor)cmd.executor).deferred = true
        cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
        assert events == []
        assert cmd.executor.waitFor() == 2
        assert events == ['before', 'start', 'wait', 'after 2']
    }

    @Test
    void 'a host hook can change the exit status'() {
        Command cmd = command(new RecordingHook(exitCodeAfter: 7), new FakeExecutor(exitCode: 0))
        cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
        assert cmd.executor.waitFor() == 7
    }

    @Test
    void 'a failing beforeStart prevents the command starting'() {
        Command cmd = command(new RecordingHook(failBefore: true), new FakeExecutor())
        try {
            cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
            assert false : 'expected the hook failure to fail the command'
        }
        catch(PipelineError e) {
            assert e.message.contains('could not be started because recorder failed: upload failed')
        }
        assert events == ['before', 'after 1']
    }

    @Test
    void 'hooks are completed if the executor fails to start the command'() {
        Command cmd = command(new RecordingHook(), new FakeExecutor(failStart: true))
        try {
            cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
            assert false : 'expected the start failure to be thrown'
        }
        catch(IllegalStateException e) {
            assert e.message == 'submission failed'
        }
        assert events == ['before', 'start', 'after 1']
    }

    @Test
    void 'host hooks do not run in test mode'() {
        Runner.testMode = true
        Command cmd = command(new RecordingHook(), new FakeExecutor())
        try {
            cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
            assert false : 'expected test mode to stop the command'
        }
        catch(PipelineTestAbort e) {
        }
        assert events == []
    }

    @Test
    void 'commands without host hooks are unaffected'() {
        Command cmd = command(null, new FakeExecutor(exitCode: 3))
        cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
        assert cmd.executor.waitFor() == 3
        assert events == ['start', 'wait']
        assert ((ThrottledDelegatingCommandExecutor)cmd.executor).hostHooks == null
    }

    @Test
    void 'a resumed command completes the hooks started by an earlier process'() {
        Command cmd = command(new RecordingHook(exitCodeAfter: 5), new FakeExecutor(exitCode: 0))
        cmd.executor.start([:], cmd, new StringBuilder(), new StringBuilder())
        assert new File(tmp.root, '21').exists()

        // As a restarted Bpipe does: load the saved command and wait on its executor
        Command resumed = Command.load(new File(tmp.root, '21'))
        assert !resumed.is(cmd)
        assert resumed.executor.waitFor() == 5
        assert events == ['before', 'start', 'wait', 'after 0']
    }
}
