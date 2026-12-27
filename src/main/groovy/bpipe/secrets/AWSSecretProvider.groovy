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

import java.time.Duration

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.core.exception.SdkServiceException
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sts.StsClient
import software.amazon.awssdk.services.sts.StsClientBuilder
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest
import software.amazon.awssdk.services.sts.model.Credentials
import software.amazon.awssdk.services.sts.model.GetSessionTokenRequest

import bpipe.Config
import bpipe.PipelineError
import bpipe.Utils
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * A secret that is a set of temporary AWS credentials, minted with AWS STS:
 *
 * <pre>
 * secrets {
 *     s3_upload {
 *         type = "aws"
 *         role_arn = "arn:aws:iam::123456789012:role/pipeline-upload" // optional
 *         profile = "lab"             // optional: where the credentials used to call STS come from
 *         region = "ap-southeast-2"   // optional
 *         lifetime_buffer = "1:00:00"
 *     }
 * }
 * </pre>
 *
 * With <code>role_arn</code>, the credentials are for that role (STS AssumeRole), and may be
 * narrowed further with <code>session_policy</code>. Without it, they are temporary credentials
 * for the caller's own IAM user (STS GetSessionToken), which requires the source credentials to
 * be long-term IAM user keys.
 * <p>
 * The source credentials come from <code>access_key</code> and <code>access_secret</code> if set,
 * else from <code>profile</code> if set, otherwise from the standard AWS provider chain
 * (environment variables, <code>~/.aws</code> profiles including SSO, container and instance roles).
 * As for the AWSEC2 executor, <code>access_key</code> and <code>access_secret</code> (also accepted
 * as <code>accessKey</code> / <code>accessSecret</code>) may be URL objects, eg:
 * <code>access_key = new URL('https://keys.example.org/access_key/prod')</code>, in which case the
 * value is fetched from the URL (authenticated from <code>~/.netrc</code> if it has an entry for
 * the host; see {@link Utils#resolvePossibleAuthenticatedURL}). They are fetched again each time
 * credentials are issued, so a key server that rotates keys is followed.
 * <p>
 * Credentials are requested for the command's walltime plus <code>lifetime_buffer</code>,
 * limited to at least 15 minutes (the STS minimum) and at most <code>max_lifetime</code>
 * (default 12 hours for AssumeRole, 36 hours for GetSessionToken, the STS maximums). Note that
 * a role's own maximum session duration (1 hour unless changed) and STS's 1 hour limit for
 * role chaining (when the source credentials are themselves from a role) may be lower: set
 * <code>max_lifetime</code> accordingly.
 * <p>
 * The job receives <code>AWS_ACCESS_KEY_ID</code>, <code>AWS_SECRET_ACCESS_KEY</code>,
 * <code>AWS_SESSION_TOKEN</code> and <code>AWS_CREDENTIAL_EXPIRATION</code>, plus
 * <code>AWS_REGION</code> and <code>AWS_DEFAULT_REGION</code> if <code>region</code> is set.
 */
@Log
@CompileStatic
class AWSSecretProvider implements SecretProvider {

    static final long MIN_LIFETIME_MS = 15 * 60 * 1000L

    static final long MAX_ASSUME_ROLE_MS = 12 * 3600 * 1000L

    static final long MAX_SESSION_TOKEN_MS = 36 * 3600 * 1000L

    String name

    String roleArn

    String profile

    String region

    String endpoint

    String externalId

    String sessionPolicy

    String sessionName

    /**
     * Long-term access key id to call STS with: a String or a URL to fetch it from
     */
    Object accessKey

    /**
     * Secret access key matching {@link #accessKey}: a String or a URL to fetch it from
     */
    Object accessSecret

    long maxLifetimeMs

    private StsClient sts

    /**
     * Access key id of the source credentials the STS client last signed a request with,
     * recorded by {@link RecordingCredentialsProvider} so that each issued lease can say which
     * long-term key it was minted from (null if unknown, eg: STS was not called)
     */
    private volatile String lastSourceAccessKeyId

    @Override
    void configure(String name, Map<String,Object> config) {
        this.name = name
        this.roleArn = stringValue(config, 'role_arn')
        this.profile = stringValue(config, 'profile')
        this.region = stringValue(config, 'region')
        this.endpoint = stringValue(config, 'endpoint')
        this.externalId = stringValue(config, 'external_id')
        this.sessionPolicy = stringValue(config, 'session_policy')
        this.accessKey = credentialValue(config, 'access_key', 'accessKey')
        this.accessSecret = credentialValue(config, 'access_secret', 'accessSecret')

        if((accessKey == null) != (accessSecret == null))
            throw new PipelineError("Secret $name must set both access_key and access_secret, or neither")

        if(accessKey != null && profile)
            throw new PipelineError("Secret $name sets both profile and access_key / access_secret: please choose one source of credentials")

        if(!roleArn && (externalId || sessionPolicy))
            throw new PipelineError("Secret $name sets external_id or session_policy, which require role_arn to be set")

        long stsMax = roleArn ? MAX_ASSUME_ROLE_MS : MAX_SESSION_TOKEN_MS
        if(config.containsKey('max_lifetime')) {
            try {
                maxLifetimeMs = Utils.walltimeToMs(config.get('max_lifetime'))
            }
            catch(Exception e) {
                throw new PipelineError("Unable to parse max_lifetime value '${config.get('max_lifetime')}' for secret $name: expected HH:MM:SS or a number of seconds")
            }
            if(maxLifetimeMs < MIN_LIFETIME_MS || maxLifetimeMs > stsMax)
                throw new PipelineError("max_lifetime for secret $name must be between 0:15:00 and ${ManagedSecret.formatMs(stsMax)}")
        }
        else {
            maxLifetimeMs = stsMax
        }

        // Role session names appear in CloudTrail, so make them identify the pipeline
        String pid = Config.config?.get('pid')?.toString() ?: 'unknown'
        this.sessionName = "bpipe-${pid}-${name}".replaceAll('[^\\w+=,.@-]', '_').take(64)
    }

    @Override
    SecretLease issue(long requestedLifetimeMs) {
        int durationSeconds = (int)(Math.min(Math.max(requestedLifetimeMs, MIN_LIFETIME_MS), maxLifetimeMs) / 1000L)

        Credentials credentials
        String description
        lastSourceAccessKeyId = null
        try {
            if(roleArn) {
                AssumeRoleRequest.Builder reqBuilder = AssumeRoleRequest.builder()
                    .roleArn(roleArn)
                    .roleSessionName(sessionName)
                    .durationSeconds(durationSeconds)
                if(externalId)
                    reqBuilder.externalId(externalId)
                if(sessionPolicy)
                    reqBuilder.policy(sessionPolicy)
                AssumeRoleRequest request = reqBuilder.build()
                log.info "Assuming role $roleArn for secret $name with duration ${durationSeconds}s"
                credentials = assumeRole(request)
                description = "role $roleArn, session $sessionName"
            }
            else {
                log.info "Requesting session token for secret $name with duration ${durationSeconds}s"
                credentials = getSessionToken(GetSessionTokenRequest.builder().durationSeconds(durationSeconds).build())
                description = "session token"
            }
        }
        catch(AwsServiceException e) {
            AwsErrorDetails details = e.awsErrorDetails()
            String errMessage = details?.errorMessage() ?: e.getMessage()
            String errCode = details?.errorCode() ?: ''
            String hint = ''
            if(errMessage?.contains('DurationSeconds'))
                hint = " Set max_lifetime for the secret to at most the allowed duration" +
                       (roleArn ? ", or increase the role's maximum session duration." : ".")
            throw new PipelineError("AWS STS ${roleArn ? 'AssumeRole for ' + roleArn : 'GetSessionToken'} failed for secret $name: " +
                                    "$errMessage ($errCode).$hint")
        }
        catch(SdkClientException e) {
            throw new PipelineError("Unable to obtain AWS credentials to issue secret $name" +
                                    (profile ? " (using profile $profile)" : '') + ": ${e.message}")
        }

        Map<String,String> values = new LinkedHashMap<String,String>()
        values.AWS_ACCESS_KEY_ID = credentials.accessKeyId()
        values.AWS_SECRET_ACCESS_KEY = credentials.secretAccessKey()
        values.AWS_SESSION_TOKEN = credentials.sessionToken()
        values.AWS_CREDENTIAL_EXPIRATION = credentials.expiration().toString()
        if(region) {
            values.AWS_REGION = region
            values.AWS_DEFAULT_REGION = region
        }

        // Access key ids are not secret: the issued one identifies the session in CloudTrail, and the
        // source one identifies which long-term key it was minted from (eg: to trace a rotated key).
        // Both go in the description, so they are also logged each time a job reuses the lease.
        String sourceKeyId = lastSourceAccessKeyId ?: 'unknown'
        log.info "Minted AWS credentials for secret $name: access key ${credentials.accessKeyId()} from source access key $sourceKeyId ($description), expiring ${values.AWS_CREDENTIAL_EXPIRATION}"
        return new SecretLease(values, credentials.expiration().toEpochMilli(), "$description, access key ${credentials.accessKeyId()}, source access key $sourceKeyId")
    }

    /**
     * Call STS AssumeRole (overridden in tests)
     */
    protected Credentials assumeRole(AssumeRoleRequest request) {
        return getSts().assumeRole(request).credentials()
    }

    /**
     * Call STS GetSessionToken (overridden in tests)
     */
    protected Credentials getSessionToken(GetSessionTokenRequest request) {
        return getSts().getSessionToken(request).credentials()
    }

    private synchronized StsClient getSts() {
        if(sts != null)
            return sts

        AwsCredentialsProvider source = new RecordingCredentialsProvider(getSourceCredentialsProvider())

        // STS needs a region to sign requests: us-east-1 uses the global endpoint
        String stsRegion = region ?: System.getenv('AWS_REGION') ?: System.getenv('AWS_DEFAULT_REGION') ?: 'us-east-1'

        StsClientBuilder builder = StsClient.builder().credentialsProvider(source).region(Region.of(stsRegion))
        if(endpoint)
            builder.endpointOverride(URI.create(endpoint))

        sts = builder.build()
        return sts
    }

    /**
     * The credentials used to call STS
     */
    protected AwsCredentialsProvider getSourceCredentialsProvider() {
        if(accessKey != null)
            return new ConfiguredCredentialsProvider()
        if(profile)
            return ProfileCredentialsProvider.create(profile)
        return DefaultCredentialsProvider.create()
    }

    /**
     * Passes through the source credentials, recording the access key id that the STS client
     * signs with in {@link #lastSourceAccessKeyId}
     */
    class RecordingCredentialsProvider implements AwsCredentialsProvider {

        final AwsCredentialsProvider delegate

        RecordingCredentialsProvider(AwsCredentialsProvider delegate) {
            this.delegate = delegate
        }

        @Override
        AwsCredentials resolveCredentials() {
            AwsCredentials credentials = delegate.resolveCredentials()
            lastSourceAccessKeyId = credentials.accessKeyId()
            return credentials
        }
    }

    /**
     * Credentials from <code>access_key</code> / <code>access_secret</code>, resolving
     * URL values each time they are requested (the STS client asks once per request, ie: once
     * per issued lease), so that keys rotated by the server are picked up.
     */
    class ConfiguredCredentialsProvider implements AwsCredentialsProvider {

        @Override
        AwsCredentials resolveCredentials() {
            return AwsBasicCredentials.create(resolve('access_key', accessKey), resolve('access_secret', accessSecret))
        }

        private String resolve(String setting, Object value) {
            String result
            try {
                result = Utils.resolvePossibleAuthenticatedURL(value)?.trim()
            }
            catch(Exception e) {
                // Reported by issue() as being unable to obtain the source credentials
                throw SdkClientException.builder().message("failed to retrieve $setting from $value: ${e.message}").build()
            }
            if(!result)
                throw SdkClientException.builder().message("$setting is empty" + (value instanceof URL ? " (retrieved from $value)" : '')).build()
            return result
        }
    }

    /**
     * A credential setting under either of its accepted names: a String, a URL, or null
     */
    private Object credentialValue(Map<String,Object> config, String key, String alias) {
        if(config.containsKey(key) && config.containsKey(alias))
            throw new PipelineError("Secret $name sets both $key and $alias: please set only one")
        Object value = config.containsKey(key) ? config.get(key) : config.get(alias)
        if(value == null || value instanceof URL)
            return value
        if(value instanceof CharSequence)
            return value.toString() ?: null
        throw new PipelineError("Secret $name setting $key should be a string or a URL (eg: new URL('https://...')) but it was a ${value.class.simpleName}")
    }

    private static String stringValue(Map<String,Object> config, String key) {
        Object value = config.get(key)
        return value ? value.toString() : null
    }
}