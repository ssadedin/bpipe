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

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

import bpipe.PipelineError
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * A secret whose values are read from a file, in the same format as <code>job.env</code>
 * (the <code>docker run --env-file</code> format): one <code>NAME=value</code> per line,
 * values taken literally, <code>#</code> lines and blank lines ignored.
 *
 * <pre>
 * secrets {
 *     github {
 *         type = "file"
 *         path = "~/.secrets/github.env"
 *     }
 * }
 * </pre>
 *
 * The file is read each time a command needs the secret, so changes to it are picked up by
 * commands that start afterwards. A warning is logged if other users can read it.
 */
@Log
@CompileStatic
class FileSecretProvider implements SecretProvider {

    String name

    File file

    @Override
    void configure(String name, Map<String,Object> config) {
        this.name = name
        Object path = config.get('path')
        if(!path)
            throw new PipelineError("Secret $name of type file must set path to the file containing its values")

        String pathString = path.toString()
        if(pathString == '~' || pathString.startsWith('~/'))
            pathString = System.getProperty('user.home') + pathString.substring(1)
        this.file = new File(pathString).absoluteFile
    }

    @Override
    SecretLease issue(long requestedLifetimeMs) {
        if(!file.exists())
            throw new PipelineError("The file $file for secret $name does not exist")

        if(!file.canRead())
            throw new PipelineError("The file $file for secret $name cannot be read")

        warnIfReadableByOthers()

        Map<String,String> values = new LinkedHashMap<String,String>()
        int lineNumber = 0
        for(String line in file.readLines('UTF-8')) {
            ++lineNumber
            if(line.isEmpty() || line.startsWith('#'))
                continue

            int eq = line.indexOf('=')
            // Note: the message must not include the line, since it may hold a secret value
            if(eq <= 0)
                throw new PipelineError("Line $lineNumber of file $file for secret $name is not in the form NAME=value")

            values[line.substring(0, eq)] = line.substring(eq+1)
        }

        if(values.isEmpty())
            throw new PipelineError("The file $file for secret $name does not contain any values")

        return new SecretLease(values, null, "file $file")
    }

    private void warnIfReadableByOthers() {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file.toPath())
            if(perms.contains(PosixFilePermission.GROUP_READ) || perms.contains(PosixFilePermission.OTHERS_READ))
                log.warning "The file $file for secret $name can be read by other users: consider chmod 600 $file"
        }
        catch(UnsupportedOperationException e) {
            // Not a POSIX file system: nothing to check
        }
    }
}
