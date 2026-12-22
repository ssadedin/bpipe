/*
 * Copyright (c) 2019 MCRI, authors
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
package bpipe.storage

import static org.junit.Assert.*

import org.junit.After
import org.junit.Before
import org.junit.Test

import com.sun.net.httpserver.HttpServer

import bpipe.Config
import bpipe.PipelineError

/**
 * Tests that S3 storage credentials may be given as URLs (as for the AWSEC2 executor),
 * using a local HTTP server as the key server.
 */
class S3StorageLayerTest {

    HttpServer server

    String base

    int keyRequests = 0

    def savedUserConfig

    @Before
    void setUp() {
        savedUserConfig = Config.userConfig
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { exchange ->
            String path = exchange.requestURI.path
            int code = 200
            String body
            if(path == '/access_key/prod')
                body = "AKIAROTATED${++keyRequests}\n"
            else
            if(path == '/secret_access_key/prod')
                body = 'secret/from+url\n'
            else {
                code = 503
                body = 'unavailable'
            }
            byte[] bytes = body.getBytes('UTF-8')
            exchange.sendResponseHeaders(code, bytes.length)
            exchange.responseBody.withStream { it.write(bytes) }
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After
    void tearDown() {
        server?.stop(0)
        Config.userConfig = savedUserConfig
    }

    @Test
    void urlCredentialsFromTopLevelConfig() {
        // The documented AWSEC2 setup: keys at the top level, inherited by the S3 storage.
        // (StorageLayer.create is memoized by name, so use a name unique to this test)
        Config.userConfig = new ConfigSlurper().parse("""
            accessKey = new URL('$base/access_key/prod')
            accessSecret = new URL('$base/secret_access_key/prod')
            filesystems {
                s3_url_test {
                    type = 'S3'
                    bucket = 'test-bucket'
                }
            }
        """)

        S3StorageLayer storage = (S3StorageLayer)StorageLayer.create('s3_url_test')
        assertTrue(storage.accessKey instanceof URL)

        String mount = storage.getMountCommand(null)
        assertTrue(mount, mount.contains('aws_access_key_id=AKIAROTATED1\n'))
        assertTrue(mount, mount.contains('aws_secret_access_key=secret/from+url\n'))
        assertFalse(mount.contains(base))

        // Fetched again for the next mount, so rotated keys are picked up
        assertTrue(storage.getMountCommand(null).contains('aws_access_key_id=AKIAROTATED2\n'))
    }

    @Test
    void stringCredentialsUnchanged() {
        S3StorageLayer storage = new S3StorageLayer(name: 's3', bucket: 'b')
        storage['accessKey'] = "AKIA${'STATIC'}"  // GString, as config values may be
        storage['accessSecret'] = 'static/secret'
        String mount = storage.getMountCommand(null)
        assertTrue(mount, mount.contains('aws_access_key_id=AKIASTATIC\n'))
        assertTrue(mount, mount.contains('aws_secret_access_key=static/secret\n'))
    }

    @Test
    void failedRetrievalIsReported() {
        S3StorageLayer storage = new S3StorageLayer(name: 's3', bucket: 'b',
            accessKey: new URL("$base/access_key/prod"), accessSecret: new URL("$base/broken"))
        try {
            storage.getMountCommand(null)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message, e.message.contains("accessSecret for S3 file system s3 from $base/broken"))
            assertTrue(e.message, e.message.contains('503'))
        }
    }
}
