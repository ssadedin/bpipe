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

import static software.amazon.nio.spi.s3.config.S3NioSpiConfiguration.*

import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

import bpipe.PipelineError
import bpipe.Utils
import bpipe.executor.CommandExecutor
import groovy.transform.CompileStatic
import groovy.transform.ToString

/**
 * An initial implementation of a storage layer for S3. 
 * <p>
 * Note: currently hard coded to mount into a directory called 'work' on 
 * cloud executors, which is also where they assume it will be. This needs to be 
 * made generic so that multiple buckets can be mounted.
 * 
 * @author simon.sadedin
 */
@CompileStatic
@ToString(includes=['bucket','region','path'])
class S3StorageLayer extends StorageLayer {
    
    String bucket 
    
    String region
    
    String path
    
    String workDirectory = "work"
    
    /**
     * The access key as configured: a String, or a URL that the value is retrieved from
     * (as for the AWSEC2 executor, eg: <code>accessKey = new URL('https://...')</code>).
     * Use {@link #resolveCredential} to get the value.
     */
    transient Object accessKey

    /**
     * The secret access key as configured: a String or a URL (see {@link #accessKey})
     */
    transient Object accessSecret
    
    private transient FileSystem fileSystem

    /*
     * Initialises the file system for the AWS S3 java nio provider
     * (software.amazon.nio.s3:aws-java-nio-spi-for-s3).
     * <p>
     * The bucket is set via the URI authority (s3://&lt;bucket&gt;/) because, unlike the
     * s3fs provider it replaces, the AWS provider scopes each FileSystem to a single
     * bucket rather than reading the bucket from the first path segment.
     */
    private void init() {
        
        if(!fileSystem.is(null))
            return 
            
        if(accessKey == null || accessSecret == null) 
            throw new PipelineError("S3 file system requires provision of accessKey and accessSecret in bpipe.config")
        
        Map<String,?> env = [:]
        env[AWS_ACCESS_KEY_PROPERTY] = resolveCredential('accessKey', accessKey)
        env[AWS_SECRET_ACCESS_KEY_PROPERTY] = resolveCredential('accessSecret', accessSecret)
        if(region)
            env[AWS_REGION_PROPERTY] = region

        this.fileSystem = FileSystems.newFileSystem(new URI("s3://$bucket/"), env, Thread.currentThread().getContextClassLoader());
    }

    @Override
    public Path toPath(String path) {
        init()
        fileSystem.getPath("/" + path)
    }

    @Override
    public String getMountCommand(CommandExecutor executor) {

        // Resolved for every mount (ie: each instance) so that keys rotated by a key server are followed
        String accessKey = resolveCredential('accessKey', this.accessKey)
        String accessSecret = resolveCredential('accessSecret', this.accessSecret)

        """
            mkdir -p ~/.aws

            mkdir -p work

            echo '
            [default]
            aws_access_key_id=$accessKey
            aws_secret_access_key=$accessSecret
            ' >  ~/.aws/credentials

           mkdir $workDirectory

           (findmnt --source s3fs --target work > /dev/null) || s3fs $bucket $workDirectory
        """
    }

    /**
     * The value of a credential setting, retrieving it if it is a URL
     */
    String resolveCredential(String setting, Object value) {
        if(value == null)
            throw new PipelineError("S3 file system requires provision of accessKey and accessSecret in bpipe.config")
        String result
        try {
            result = Utils.resolvePossibleAuthenticatedURL(value)?.trim()
        }
        catch(Exception e) {
            throw new PipelineError("Unable to retrieve $setting for S3 file system $name from $value: ${e.message}")
        }
        if(!result)
            throw new PipelineError("The $setting for S3 file system $name is empty" + (value instanceof URL ? " (retrieved from $value)" : ''))
        return result
    }
}
