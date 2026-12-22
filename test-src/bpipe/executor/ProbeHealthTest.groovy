package bpipe.executor

import java.util.function.LongSupplier

import org.junit.Test

import bpipe.ExecutedProcess
import bpipe.executor.ProbeHealth.State

class ProbeHealthTest {
    
    long now = 1_000_000L
    
    ProbeHealth health = new ProbeHealth(10 * 60000L, { now } as LongSupplier)
    
    static ExecutedProcess exited(int code, String err='') {
        new ExecutedProcess(exitValue: code, err: new StringBuilder(err), out: new StringBuilder())
    }
    
    static ExecutedProcess timedOut() {
        new ExecutedProcess(exitValue: -1, timedOut: true, err: new StringBuilder(), out: new StringBuilder())
    }
    
    @Test
    void 'still running exit code reports running'() {
        def v = health.interpret(exited(192))
        assert v.state == State.RUNNING
        assert !health.unreachable
        assert health.statusSuffix == ''
    }
    
    @Test
    void 'real exit codes are passed through'() {
        assert health.interpret(exited(0)).state == State.EXITED
        def v = health.interpret(exited(3))
        assert v.state == State.EXITED
        assert v.exitCode == 3
    }
    
    @Test
    void 'single ssh failure does not complete the command'() {
        health.interpret(exited(192))
        now += 5000
        def v = health.interpret(exited(255, 'client_loop: send disconnect: Broken pipe'))
        assert v.state == State.RUNNING
        assert v.exitCode == null
        assert v.message.contains('Broken pipe')
        assert health.unreachable
        assert health.consecutiveFailures == 1
        assert health.statusSuffix.contains('unreachable')
    }
    
    @Test
    void 'timeouts and exceptions count as failures to contact'() {
        assert health.interpret(timedOut()).state == State.RUNNING
        assert health.interpret(null, new IOException('boom')).state == State.RUNNING
        assert health.consecutiveFailures == 2
    }
    
    @Test
    void 'gives up only after grace period of continuous failure'() {
        health.interpret(exited(192))
        
        // Many rapid failures (eg: status() called repeatedly by several callers) 
        // must not exhaust the budget: it is time based
        50.times { assert health.interpret(exited(255)).state == State.RUNNING }
        
        now += 9 * 60000L
        assert health.interpret(exited(255)).state == State.RUNNING
        
        now += 2 * 60000L
        def v = health.interpret(exited(255))
        assert v.state == State.UNREACHABLE
        assert v.message.contains('last contact 11m0s ago')
    }
    
    @Test
    void 'contact resets the grace period'() {
        health.interpret(exited(192))
        now += 9 * 60000L
        assert health.interpret(exited(255)).state == State.RUNNING
        
        assert health.interpret(exited(192)).state == State.RUNNING
        assert !health.unreachable
        
        now += 9 * 60000L
        assert health.interpret(exited(255)).state == State.RUNNING
    }
    
    @Test
    void 'grace period starts at first observation when there has been no contact'() {
        // Simulates a fresh (eg: deserialised) tracker: there must be no instant give-up
        now += 60 * 60000L
        assert health.interpret(exited(255)).state == State.RUNNING
        now += 11 * 60000L
        assert health.interpret(exited(255)).state == State.UNREACHABLE
    }
    
    @Test
    void 'grace period is configurable'() {
        assert ProbeHealth.fromConfig(null).graceMs == 10 * 60000L
        assert ProbeHealth.fromConfig([:]).graceMs == 10 * 60000L
        assert ProbeHealth.fromConfig([sshProbeGraceMinutes: 30]).graceMs == 30 * 60000L
        assert ProbeHealth.fromConfig([sshProbeGraceMinutes: 0.5]).graceMs == 30000L
    }
}
