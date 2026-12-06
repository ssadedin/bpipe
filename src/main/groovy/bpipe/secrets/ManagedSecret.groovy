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
package bpipe.secrets

import java.util.concurrent.locks.ReentrantLock
import java.util.function.LongSupplier

import bpipe.PipelineError
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * One configured secret: its provider plus the lease currently being shared between commands.
 * <p>
 * Sharing and renewal: a lease with an expiry is reused for each command that needs the
 * secret as long as the time it has left covers the command's walltime (plus a small safety
 * margin). Otherwise a new lease is issued, asking for the command's walltime plus the
 * secret's <code>lifetime_buffer</code>. The buffer is therefore both the slack a job has
 * (eg: for time spent queued before its walltime starts counting) and the window during
 * which later commands can share the same lease.
 * <p>
 * Synchronisation: each secret has its own lock, held while deciding whether to reuse the
 * lease and while issuing a new one. Commands starting in parallel branches therefore never
 * issue the same secret twice at once: the first one issues, and the rest wait and then reuse
 * the result. Different secrets do not block each other.
 * <p>
 * Failures are remembered for {@link #FAILURE_MEMORY_MS}, so that when issuing fails (eg: the
 * credentials it needs have expired) hundreds of waiting commands fail quickly with the same
 * error rather than each retrying against the provider.
 */
@Log
@CompileStatic
class ManagedSecret {

    /**
     * A lease is only reused if it will still be valid this long after the command's
     * walltime has elapsed, to allow for clock differences and job start-up time
     */
    static final long RENEWAL_MARGIN_MS = 5 * 60 * 1000L

    /**
     * How long a failure to issue the secret is remembered (and reported to subsequent
     * commands) before trying again
     */
    static final long FAILURE_MEMORY_MS = 30 * 1000L

    final String name

    final SecretProvider provider

    /**
     * Extra lifetime to ask for beyond a command's walltime (lifetime_buffer)
     */
    final long bufferMs

    /**
     * Source of the current time; replaceable for tests
     */
    LongSupplier clock = { System.currentTimeMillis() } as LongSupplier

    private final ReentrantLock lock = new ReentrantLock()

    private SecretLease current

    private String lastFailure

    private long lastFailureTime

    ManagedSecret(String name, SecretProvider provider, long bufferMs) {
        this.name = name
        this.provider = provider
        this.bufferMs = bufferMs
    }

    /**
     * Return a lease that will be valid for at least <code>requiredMs</code> from now,
     * reusing the current one if possible.
     *
     * @param requiredMs    how long the values must remain valid (normally the walltime of
     *                      the command they are for)
     * @throws PipelineError if the secret cannot be issued, or can only be issued for less
     *                       than requiredMs
     */
    SecretLease acquire(long requiredMs) {
        lock.lock()
        try {
            long now = clock.getAsLong()

            if(lastFailure != null && (now - lastFailureTime) < FAILURE_MEMORY_MS)
                throw new PipelineError("Secret $name could not be issued (failed ${(int)((now - lastFailureTime)/1000)}s ago, will retry after ${(int)(FAILURE_MEMORY_MS/1000)}s): $lastFailure")

            if(current != null && current.remainingMs(now) >= requiredMs + RENEWAL_MARGIN_MS) {
                log.info "Reusing lease for secret $name: ${current.remainingMs(now)}ms remaining covers required ${requiredMs}ms: $current"
                return current
            }

            long requestedMs = requiredMs + bufferMs
            log.info "Issuing new lease for secret $name with requested lifetime ${requestedMs}ms (required ${requiredMs}ms" +
                (current != null ? ", previous lease has ${current.remainingMs(now)}ms remaining)" : ")")

            SecretLease lease
            try {
                lease = provider.issue(requestedMs)
            }
            catch(Exception e) {
                lastFailure = e.message ?: e.class.simpleName
                lastFailureTime = now
                log.severe "Failed to issue secret $name: $lastFailure"
                if(e instanceof PipelineError)
                    throw e
                throw new PipelineError("Secret $name could not be issued: $lastFailure")
            }

            lastFailure = null
            if(lease.expiresAt == null) {
                // Nothing to share: issued afresh for each command
                current = null
                return lease
            }

            long remaining = lease.remainingMs(now)
            if(remaining < requiredMs) {
                throw new PipelineError(
                    "Secret $name was issued with a lifetime of ${formatMs(remaining)}, which is shorter than the " +
                    "${formatMs(requiredMs)} walltime of the command that needs it. Reduce the command's walltime " +
                    "or allow the secret to be issued for longer.")
            }

            if(remaining < requestedMs)
                log.warning "Secret $name was issued for ${formatMs(remaining)}, less than the ${formatMs(requestedMs)} requested (walltime plus lifetime_buffer)"

            current = lease
            log.info "Issued new lease for secret $name: $lease"
            return lease
        }
        finally {
            lock.unlock()
        }
    }

    static String formatMs(long ms) {
        ms = Math.max(0L, ms)
        long totalMinutes = (long)(ms / 60000L)
        return String.format('%d:%02d:%02d', (long)(totalMinutes / 60), totalMinutes % 60, (long)((ms % 60000L) / 1000L))
    }
}
