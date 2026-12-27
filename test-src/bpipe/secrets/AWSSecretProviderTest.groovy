package bpipe.secrets

import static org.junit.Assert.*

import java.time.Instant

import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest
import software.amazon.awssdk.services.sts.model.Credentials
import software.amazon.awssdk.services.sts.model.GetSessionTokenRequest
import software.amazon.awssdk.services.sts.model.StsException

import org.junit.After
import org.junit.Test

import com.sun.net.httpserver.HttpServer

import bpipe.PipelineError
import bpipe.Utils

/**
 * Tests for {@link AWSSecretProvider} using a fake STS: the request built from configuration,
 * the variables exported, and the handling of STS errors.
 */
class AWSSecretProviderTest {

    static final long HOUR = 3600 * 1000L

    /**
     * Provider whose STS calls are recorded and answered locally
     */
    static class FakeSTSProvider extends AWSSecretProvider {
        List<Object> requests = []
        Exception failWith = null
        long now = System.currentTimeMillis()

        protected Credentials assumeRole(AssumeRoleRequest request) {
            return respond(request, request.durationSeconds())
        }

        protected Credentials getSessionToken(GetSessionTokenRequest request) {
            return respond(request, request.durationSeconds())
        }

        Credentials respond(Object request, int durationSeconds) {
            requests << request
            if(failWith)
                throw failWith
            return Credentials.builder()
                .accessKeyId('ASIAEXAMPLE')
                .secretAccessKey('secretkey/with+chars')
                .sessionToken('token==')
                .expiration(Instant.ofEpochMilli(now + durationSeconds * 1000L))
                .build()
        }
    }

    FakeSTSProvider provider(Map config) {
        FakeSTSProvider p = new FakeSTSProvider()
        p.configure('s3_upload', [type: 'aws'] + config)
        return p
    }

    @Test
    void assumeRole() {
        FakeSTSProvider p = provider(role_arn: 'arn:aws:iam::123:role/upload', external_id: 'ext', session_policy: '{"Version":"2012-10-17"}', region: 'ap-southeast-2')
        SecretLease lease = p.issue(3 * HOUR)

        AssumeRoleRequest request = (AssumeRoleRequest)p.requests[0]
        assertEquals('arn:aws:iam::123:role/upload', request.roleArn())
        assertEquals(3 * 3600, request.durationSeconds())
        assertEquals('ext', request.externalId())
        assertEquals('{"Version":"2012-10-17"}', request.policy())
        assertTrue(request.roleSessionName() ==~ /bpipe-.*-s3_upload/)

        assertEquals([
            AWS_ACCESS_KEY_ID: 'ASIAEXAMPLE',
            AWS_SECRET_ACCESS_KEY: 'secretkey/with+chars',
            AWS_SESSION_TOKEN: 'token==',
            AWS_CREDENTIAL_EXPIRATION: Instant.ofEpochMilli(p.now + 3 * HOUR).toString(),
            AWS_REGION: 'ap-southeast-2',
            AWS_DEFAULT_REGION: 'ap-southeast-2',
        ], lease.values)
        assertEquals(p.now + 3 * HOUR, lease.expiresAt)
        assertTrue(lease.description.contains('arn:aws:iam::123:role/upload'))
        assertFalse(lease.toString().contains('secretkey'))
        assertFalse(lease.toString().contains('token=='))
        // STS is faked, so no source credentials were used
        assertTrue(lease.description, lease.description.contains('source access key unknown'))
    }

    @Test
    void sessionTokenWithoutRole() {
        FakeSTSProvider p = provider([:])
        SecretLease lease = p.issue(2 * HOUR)
        assertTrue(p.requests[0] instanceof GetSessionTokenRequest)
        assertEquals(2 * 3600, ((GetSessionTokenRequest)p.requests[0]).durationSeconds())
        assertFalse(lease.values.containsKey('AWS_REGION'))
    }

    @Test
    void durationIsClamped() {
        FakeSTSProvider p = provider(role_arn: 'arn:aws:iam::123:role/upload')
        p.issue(60 * 1000L)
        assertEquals(15 * 60, ((AssumeRoleRequest)p.requests[0]).durationSeconds())
        p.issue(20 * HOUR)
        assertEquals(12 * 3600, ((AssumeRoleRequest)p.requests[1]).durationSeconds())

        p = provider([:])
        p.issue(48 * HOUR)
        assertEquals(36 * 3600, ((GetSessionTokenRequest)p.requests[0]).durationSeconds())

        p = provider(role_arn: 'arn:aws:iam::123:role/upload', max_lifetime: '1:00:00')
        p.issue(3 * HOUR)
        assertEquals(3600, ((AssumeRoleRequest)p.requests[0]).durationSeconds())
    }

    @Test
    void invalidConfiguration() {
        for(Map config in [[external_id: 'x'], [session_policy: '{}'], [role_arn: 'r', max_lifetime: '13:00:00'],
                           [max_lifetime: '0:05:00'], [max_lifetime: 'forever']]) {
            try {
                provider(config)
                fail("Expected $config to be rejected")
            }
            catch(PipelineError e) {
                // expected
            }
        }
    }

    @Test
    void durationErrorGivesHint() {
        FakeSTSProvider p = provider(role_arn: 'arn:aws:iam::123:role/upload')
        AwsErrorDetails details = AwsErrorDetails.builder()
            .errorCode('ValidationError')
            .errorMessage('The requested DurationSeconds exceeds the MaxSessionDuration set for this role.')
            .serviceName('sts')
            .build()
        p.failWith = StsException.builder()
            .message('The requested DurationSeconds exceeds the MaxSessionDuration set for this role.')
            .awsErrorDetails(details)
            .statusCode(400)
            .build()
        try {
            p.issue(3 * HOUR)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message, e.message.contains('max_lifetime'))
            assertTrue(e.message, e.message.contains('ValidationError'))
        }
    }

    @Test
    void missingSourceCredentials() {
        FakeSTSProvider p = provider(profile: 'lab')
        p.failWith = SdkClientException.builder().message('Unable to load AWS credentials from any provider in the chain').build()
        try {
            p.issue(HOUR)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message.contains('profile lab'))
        }
    }

    @Test
    void sharedThroughManagedSecret() {
        // End to end through the sharing layer: STS expiry drives renewal
        FakeSTSProvider p = provider(role_arn: 'arn:aws:iam::123:role/upload')
        ManagedSecret secret = new ManagedSecret('s3_upload', p, HOUR)
        secret.acquire(2 * HOUR)
        secret.acquire(1 * HOUR)
        assertEquals(1, p.requests.size())
        secret.acquire(4 * HOUR)
        assertEquals(2, p.requests.size())
        assertEquals(5 * 3600, ((AssumeRoleRequest)p.requests[1]).durationSeconds())
    }

    @Test
    void registeredAsType() {
        SecretManager m = new SecretManager([s: [type: 'aws', role_arn: 'arn:aws:iam::123:role/x']])
        assertTrue(m.get('s').provider instanceof AWSSecretProvider)
    }

    /**
     * Local HTTP server standing in for a key server (and STS): path to response,
     * where a response is a body, or [code, body]. Requests are recorded.
     */
    HttpServer server

    Map<String,Object> responses = [:]

    List<Map> received = Collections.synchronizedList([])

    String startServer() {
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { exchange ->
            received << [path: exchange.requestURI.path, headers: exchange.requestHeaders, body: exchange.requestBody.text]
            Object response = responses[exchange.requestURI.path]
            if(response instanceof Closure)
                response = ((Closure)response)()
            int code = response instanceof List ? (int)response[0] : (response == null ? 404 : 200)
            byte[] body = (response instanceof List ? response[1] : (response ?: 'not found')).toString().getBytes('UTF-8')
            exchange.sendResponseHeaders(code, body.length)
            exchange.responseBody.withStream { it.write(body) }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}"
    }

    @After
    void stopServer() {
        server?.stop(0)
    }

    @Test
    void credentialsFromStrings() {
        AWSSecretProvider p = new AWSSecretProvider()
        p.configure('s', [type: 'aws', access_key: 'AKIASTATIC', access_secret: 'static/secret'])
        def creds = p.getSourceCredentialsProvider().resolveCredentials()
        assertEquals('AKIASTATIC', creds.accessKeyId())
        assertEquals('static/secret', creds.secretAccessKey())
    }

    @Test
    void credentialsFromURLsAreFetchedEachTime() {
        String base = startServer()
        int n = 0
        responses['/access_key/prod'] = { "AKIAROTATED${++n}\n" }
        responses['/secret_access_key/prod'] = 'secret/from+url\n'

        AWSSecretProvider p = new AWSSecretProvider()
        // camelCase names, as used for the AWSEC2 executor
        p.configure('s', [type: 'aws', accessKey: new URL("$base/access_key/prod"), accessSecret: new URL("$base/secret_access_key/prod")])

        def provider = p.getSourceCredentialsProvider()
        def creds = provider.resolveCredentials()
        assertEquals('AKIAROTATED1', creds.accessKeyId())
        assertEquals('secret/from+url', creds.secretAccessKey())

        // A rotated key is picked up
        assertEquals('AKIAROTATED2', provider.resolveCredentials().accessKeyId())
    }

    @Test
    void credentialURLFailureIsReported() {
        String base = startServer()
        responses['/key'] = 'AKIAOK'
        responses['/secret'] = [503, 'unavailable']
        AWSSecretProvider p = new AWSSecretProvider()
        p.configure('s', [type: 'aws', access_key: new URL("$base/key"), access_secret: new URL("$base/secret")])
        try {
            p.issue(HOUR)
            fail()
        }
        catch(PipelineError e) {
            assertTrue(e.message, e.message.contains('Unable to obtain AWS credentials to issue secret s'))
            assertTrue(e.message, e.message.contains("$base/secret"))
            assertTrue(e.message, e.message.contains('503'))
        }

        // Nothing should have been sent to (real) STS
        assertEquals(['/key', '/secret'], received*.path)
    }

    @Test
    void issueWithURLCredentialsSignsSTSRequest() {
        // End to end through the real STS client, pointed at the local server
        String base = startServer()
        responses['/access_key/prod'] = 'AKIAFROMURL\n'
        responses['/secret_access_key/prod'] = 'secret/from+url\n'
        responses['/'] = """<GetSessionTokenResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/">
            <GetSessionTokenResult><Credentials>
              <SessionToken>sessiontoken</SessionToken><SecretAccessKey>tempsecret</SecretAccessKey>
              <Expiration>2030-01-01T00:00:00Z</Expiration><AccessKeyId>ASIATEMP</AccessKeyId>
            </Credentials></GetSessionTokenResult>
            <ResponseMetadata><RequestId>req-1</RequestId></ResponseMetadata>
            </GetSessionTokenResponse>"""

        AWSSecretProvider p = new AWSSecretProvider()
        p.configure('s', [type: 'aws', region: 'ap-southeast-2', endpoint: base,
                          access_key: new URL("$base/access_key/prod"), access_secret: new URL("$base/secret_access_key/prod")])
        SecretLease lease = p.issue(HOUR)

        assertEquals('ASIATEMP', lease.values.AWS_ACCESS_KEY_ID)
        assertEquals('tempsecret', lease.values.AWS_SECRET_ACCESS_KEY)
        assertEquals('sessiontoken', lease.values.AWS_SESSION_TOKEN)

        Map stsRequest = received.find { it.path == '/' }
        assertTrue(stsRequest.body.contains('Action=GetSessionToken'))
        assertTrue(stsRequest.headers.getFirst('Authorization').contains('Credential=AKIAFROMURL/'))

        // The lease records which long-term key it was minted from
        assertTrue(lease.description, lease.description.contains('source access key AKIAFROMURL'))
        assertTrue(lease.toString().contains('source access key AKIAFROMURL'))
    }

    @Test
    void invalidCredentialConfiguration() {
        for(Map config in [[access_key: 'AKIA'], [access_secret: 's'], [access_key: 'AKIA', access_secret: 's', profile: 'lab'],
                           [access_key: 'AKIA', accessKey: 'AKIA', access_secret: 's'], [access_key: 42, access_secret: 's']]) {
            try {
                provider(config)
                fail("Expected $config to be rejected")
            }
            catch(PipelineError e) {
                // expected
            }
        }
    }

    @Test
    void resolvePossibleAuthenticatedURL() {
        assertNull(Utils.resolvePossibleAuthenticatedURL(null))
        assertEquals('plain', Utils.resolvePossibleAuthenticatedURL('plain'))
        assertEquals('gstring', Utils.resolvePossibleAuthenticatedURL("g${'string'}"))
        try {
            Utils.resolvePossibleAuthenticatedURL(42)
            fail()
        }
        catch(PipelineError e) {
            // expected
        }
    }
}