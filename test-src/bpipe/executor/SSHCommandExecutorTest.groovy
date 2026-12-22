package bpipe.executor

import java.util.function.LongSupplier

import org.junit.Test

import bpipe.CommandStatus
import bpipe.ExecutedProcess

class SSHCommandExecutorTest {
    
    static class ScriptedProbeSSHExecutor extends SSHCommandExecutor {
        List<Integer> probeExitCodes
        
        @Override
        public ExecutedProcess ssh(Map options=[:], String cmd, Closure builder=null) {
            Integer code = probeExitCodes.remove(0)
            if(code == null)
                throw new IOException('Simulated ssh I/O error')
            return new ExecutedProcess(exitValue: code, out: new StringBuilder(), err: new StringBuilder('Broken pipe'))
        }
    }
    
    @Test
    void 'probe tolerates transient ssh failures and then fails after grace period'() {
        long now = 0
        def exe = new ScriptedProbeSSHExecutor(probeExitCodes: [255, null, 192, 255, 255], processId: '1', 
                                               hostname: 'test.host', commandId: 'cmd1', workingDirectory: '/tmp')
        exe.probeHealthTracker = new ProbeHealth(60000L, { now } as LongSupplier)
        
        3.times {
            assert exe.status() == CommandStatus.RUNNING.name()
            now += 5000
        }
        assert !exe.finished
        
        assert exe.status() == CommandStatus.RUNNING.name()
        now += 61000
        assert exe.status() == CommandStatus.COMPLETE.name()
        assert exe.exitCode == -1
    }
    
    @Test
    void 'probe passes through real exit code'() {
        def exe = new ScriptedProbeSSHExecutor(probeExitCodes: [255, 0], processId: '1', 
                                               hostname: 'test.host', commandId: 'cmd1', workingDirectory: '/tmp')
        assert exe.status() == CommandStatus.RUNNING.name()
        assert exe.status() == CommandStatus.COMPLETE.name()
        assert exe.exitCode == 0
    }
}
