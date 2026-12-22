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

import java.util.function.LongSupplier
import java.util.logging.Logger

import bpipe.ExecutedProcess
import groovy.transform.CompileStatic

/**
 * Interprets the result of the periodic "has the remote command finished yet?" ssh probe
 * used by {@link SSHCommandExecutor} and {@link AWSEC2CommandExecutor}, and tracks how long
 * it has been since the remote host was last successfully contacted.
 * <p>
 * The motivation: those executors probe the remote host every few seconds for the entire
 * life of a command, which can be many hours. Previously a single failed ssh connection
 * (exit code 255, which is what ssh itself returns for connection / I/O errors) was read as
 * the <i>remote command's</i> exit code, so one network blip marked a perfectly healthy job
 * as failed, and for cloud executors also terminated the instance underneath it.
 * <p>
 * Now a failure to <i>contact</i> the host (ssh exit 255, a probe timeout, or an exception
 * running ssh) only means "status unknown": the command is reported as still running until
 * the host has been unreachable for longer than a grace period, after which we give up.
 * <p>
 * Design notes:
 * <ul>
 * <li>The budget is <b>time based, not a count</b>, because <code>status()</code> is called
 *     from many places (CommandManager, ExecutorPool, PooledExecutor, bpipe stop, ...),
 *     some of them several times back-to-back, so a failure count would advance at a rate
 *     that depends on who is asking.
 * <li>Instances are meant to be held in a <code>transient</code> field: executors are
 *     serialised, and a persisted "last contact" timestamp would look like a huge outage
 *     after a restart. The clock therefore starts lazily at the first observation.
 * <li>Methods are synchronized because <code>status()</code> is called from multiple threads.
 * <li>A probe that does reach the host and returns any code other than "still running"
 *     is a real result read from the exit file and is passed straight through.
 * </ul>
 */
@CompileStatic
class ProbeHealth {
    
    static final Logger log = Logger.getLogger('ProbeHealth')
    
    /**
     * Exit code ssh uses for its own failures (as opposed to the remote command's exit code)
     */
    static final int SSH_ERROR_EXIT_CODE = 255
    
    /**
     * Exit code the probe script uses to signal "exit file not present yet"
     */
    static final int STILL_RUNNING_EXIT_CODE = 192
    
    /**
     * Default for the <code>sshProbeGraceMinutes</code> config attribute
     */
    static final int DEFAULT_GRACE_MINUTES = 10
    
    enum State { 
        /** command is running, or its status is temporarily unknown but within the grace period */
        RUNNING, 
        /** the probe read a real exit code for the command */
        EXITED, 
        /** the host has been unreachable for longer than the grace period */
        UNREACHABLE 
    }
    
    static class Verdict {
        State state
        Integer exitCode
        String message
        String toString() { "$state${exitCode != null ? ' (exit ' + exitCode + ')' : ''}${message ? ': ' + message : ''}" }
    }
    
    final long graceMs
    
    private final LongSupplier clock
    
    /**
     * Time of the last probe that reached the host, or of the first observation if
     * none has yet (so that the grace period starts from when we first started looking).
     * -1 = nothing observed yet.
     */
    private long lastContactMs = -1
    
    private int consecutiveFailures = 0
    
    private String lastFailure = null
    
    ProbeHealth(long graceMs, LongSupplier clock = { System.currentTimeMillis() } as LongSupplier) {
        this.graceMs = graceMs
        this.clock = clock
    }
    
    /**
     * Create an instance using the <code>sshProbeGraceMinutes</code> attribute of the given
     * config (which may be null, eg: when the command was not available after deserialisation)
     */
    static ProbeHealth fromConfig(Map config) {
        Object minutes = config?.getOrDefault('sshProbeGraceMinutes', DEFAULT_GRACE_MINUTES)
        if(minutes == null)
            minutes = DEFAULT_GRACE_MINUTES
        return new ProbeHealth((long)(((Number)minutes).doubleValue() * 60000L))
    }
    
    /**
     * Interpret the outcome of a probe. Exactly one of <code>probe</code> and <code>error</code>
     * should be non-null: <code>error</code> is supplied when running ssh threw rather than
     * returning a result.
     */
    synchronized Verdict interpret(ExecutedProcess probe, Throwable error=null) {
        
        if(error == null && probe != null && !probe.timedOut && probe.exitValue != SSH_ERROR_EXIT_CODE) {
            recordContact()
            if(probe.exitValue == STILL_RUNNING_EXIT_CODE)
                return new Verdict(state: State.RUNNING)
            else
                return new Verdict(state: State.EXITED, exitCode: probe.exitValue)
        }
        
        String reason
        if(error != null)
            reason = "error running ssh: $error"
        else
        if(probe == null)
            reason = "no probe result"
        else
        if(probe.timedOut)
            reason = "probe timed out"
        else
            reason = "ssh failed with exit code $SSH_ERROR_EXIT_CODE: " + (probe.err?.toString()?.trim() ?: 'no error output')
            
        return recordFailure(reason)
    }
    
    private void recordContact() {
        if(consecutiveFailures > 0)
            log.info "Probe contact restored after $consecutiveFailures failed attempt(s) over ${formatMs(msSinceContact())}"
        lastContactMs = clock.getAsLong()
        consecutiveFailures = 0
        lastFailure = null
    }
    
    private Verdict recordFailure(String reason) {
        if(lastContactMs < 0)
            lastContactMs = clock.getAsLong()
            
        ++consecutiveFailures
        lastFailure = reason
        
        long sinceContact = msSinceContact()
        String message = "attempt $consecutiveFailures, last contact ${formatMs(sinceContact)} ago, " + 
                         "will give up after ${formatMs(graceMs)}: $reason"
        
        if(sinceContact > graceMs) {
            return new Verdict(state: State.UNREACHABLE, message: message)
        }

        return new Verdict(state: State.RUNNING, message: message)
    }
    
    private long msSinceContact() {
        lastContactMs < 0 ? 0L : clock.getAsLong() - lastContactMs
    }
    
    synchronized int getConsecutiveFailures() {
        consecutiveFailures
    }
    
    /**
     * @return true if the most recent probe failed to reach the host
     */
    synchronized boolean isUnreachable() {
        consecutiveFailures > 0
    }
    
    /**
     * A short human readable description for inclusion in status messages, or empty string
     * if the host is not currently failing probes.
     */
    synchronized String getStatusSuffix() {
        if(consecutiveFailures == 0)
            return ''
        return " (unreachable for ${formatMs(msSinceContact())}, $consecutiveFailures failed probe(s))"
    }
    
    static String formatMs(long ms) {
        long secs = (long)(ms / 1000)
        if(secs < 60)
            return "${secs}s"
        return "${(long)(secs/60)}m${secs % 60}s"
    }
}
