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
 * A source of secret values for commands: one type of entry in the <code>secrets</code>
 * section of <code>bpipe.config</code>, eg:
 *
 * <pre>
 * secrets {
 *     my_token {
 *         type = "file"
 *         path = "~/.secrets/my_token.env"
 *     }
 * }
 * </pre>
 *
 * One provider instance is created per configured secret (see {@link SecretManager}).
 * Providers do not need to be thread safe: {@link ManagedSecret} never calls
 * {@link #issue} concurrently for the same instance, and it takes care of sharing and
 * renewing leases.
 * <p>
 * Implementations must never put secret values into exception messages or log output.
 */
@CompileStatic
interface SecretProvider {

    /**
     * Called once, before any call to {@link #issue}.
     *
     * @param name      name of the secret in configuration, for messages
     * @param config    the secret's configuration block, as a plain map
     * @throws bpipe.PipelineError if the configuration is invalid
     */
    void configure(String name, Map<String,Object> config)

    /**
     * Issue the secret's values.
     *
     * @param requestedLifetimeMs   how long the values should remain valid for. Providers
     *                              whose values expire should aim for this, and may issue a
     *                              shorter lease if limited (the caller checks that what was
     *                              issued is long enough). Providers whose values do not
     *                              expire ignore it.
     */
    SecretLease issue(long requestedLifetimeMs)
}
