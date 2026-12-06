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

import groovy.transform.CompileStatic

/**
 * A set of secret values issued by a {@link SecretProvider}, as environment variables, with
 * the time they stop being valid.
 * <p>
 * Leases with an expiry are shared between commands by {@link ManagedSecret} until they no
 * longer cover a command's walltime. Leases without an expiry (eg: values read from a file)
 * are not cached at all: they are issued again for each command, so changes to the source
 * are picked up.
 * <p>
 * Note: {@link #toString} deliberately leaves out the values, so a lease can be logged.
 */
@CompileStatic
class SecretLease {

    /**
     * Environment variables to set for the command: name to value
     */
    final Map<String,String> values

    /**
     * When the values stop being valid (ms since the epoch), or null if they do not expire
     */
    final Long expiresAt

    /**
     * Optional non-secret description of what was issued (eg: the role assumed), recorded
     * as a comment in the secrets file and in the log
     */
    final String description

    SecretLease(Map<String,String> values, Long expiresAt, String description=null) {
        this.values = Collections.unmodifiableMap(new LinkedHashMap<String,String>(values))
        this.expiresAt = expiresAt
        this.description = description
    }

    /**
     * @return time remaining before the lease expires, or Long.MAX_VALUE if it never expires
     */
    long remainingMs(long now) {
        return expiresAt == null ? Long.MAX_VALUE : expiresAt - now
    }

    String toString() {
        "SecretLease(variables=${values.keySet()}, expires=${expiresAt == null ? 'never' : new Date(expiresAt).toInstant()}" +
            (description ? ", $description" : '') + ')'
    }
}
