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
package bpipe.aws

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region

import groovy.transform.CompileStatic

/**
 * Shared helpers for building AWS SDK v2 clients and resolving the small set of
 * credential / region settings that the various AWS features of Bpipe (the EC2
 * executor, the SQS notification channel and the STS-backed secret provider) have
 * in common.
 * <p>
 * This is deliberately <em>not</em> a general abstraction over the AWS SDK: the v1
 * and v2 SDKs differ too much to hide behind one wrapper, so each feature keeps its
 * own client construction and this class only centralises the genuinely shared bits.
 */
@CompileStatic
class AwsCredentialSupport {

    /**
     * A static credentials provider from an access key id and secret access key.
     */
    static AwsCredentialsProvider staticCredentials(String accessKey, String accessSecret) {
        StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, accessSecret))
    }

    /**
     * @return  the {@link Region} for the given region name (eg: 'ap-southeast-2'),
     *          or null if the name is blank
     */
    static Region region(String name) {
        if(name == null || name.trim().isEmpty())
            return null
        return Region.of(name.trim())
    }
}