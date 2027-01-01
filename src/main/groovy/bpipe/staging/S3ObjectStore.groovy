package bpipe.staging

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3AsyncClient
import software.amazon.awssdk.services.s3.S3AsyncClientBuilder
import software.amazon.awssdk.services.s3.model.Delete
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse
import software.amazon.awssdk.services.s3.model.GetBucketLocationRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectResponse
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.transfer.s3.S3TransferManager
import software.amazon.awssdk.transfer.s3.model.DownloadFileRequest
import software.amazon.awssdk.transfer.s3.model.UploadFileRequest

import bpipe.Config
import bpipe.Utils
import bpipe.aws.AwsCredentialSupport

import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * An S3 bucket (or a bucket in an S3 compatible store, via <code>endpoint</code>).
 * <p>
 * In the Bpipe process, credentials come from, in order: the area's <code>profile</code>
 * (in <code>~/.aws/credentials</code>), the top level <code>accessKey</code> and
 * <code>accessSecret</code> of the configuration (as used by the AWS EC2 executor, so they may be
 * URLs to retrieve the values from), or the
 * AWS SDK's default chain (environment variables, the default profile, instance or
 * container credentials). They are never saved with commands or written into jobs: on the
 * job host, the <code>aws</code> command line tool and the command's tools use their own
 * credentials (eg: an EC2 instance profile).
 */
@Log
@CompileStatic
class S3ObjectStore implements ObjectStore {

    public static final long serialVersionUID = 0L

    /**
     * Objects deleted per request (the S3 limit)
     */
    static final int DELETE_BATCH_SIZE = 1000

    String bucket

    String region

    /**
     * Endpoint URL of an S3 compatible store, or null for AWS
     */
    String endpoint

    /**
     * Name of the credentials profile to use in the Bpipe process, or null
     */
    String profile

    private transient S3AsyncClient client

    private transient S3TransferManager transferManager

    @Override
    String getId() {
        return endpoint ? "$endpoint/$bucket".toString() : "s3://$bucket".toString()
    }

    @Override
    String toUrl(String key) {
        return "s3://$bucket/$key"
    }

    @Override
    ObjectInfo stat(String key) {
        try {
            HeadObjectResponse head = await(getClient().headObject(
                HeadObjectRequest.builder().bucket(bucket).key(key).build()))
            return new ObjectInfo(size: head.contentLength(), metadata: new HashMap<String,String>(head.metadata()))
        }
        catch(S3Exception e) {
            if(e.statusCode() == 404)
                return null
            throw e
        }
    }

    @Override
    void upload(Path local, String key, Map<String,String> metadata) {
        await(getTransferManager().uploadFile(UploadFileRequest.builder()
            .source(local)
            .putObjectRequest((PutObjectRequest)PutObjectRequest.builder().bucket(bucket).key(key).metadata(metadata).build())
            .build()).completionFuture())
    }

    @Override
    void download(String key, Path local) {
        await(getTransferManager().downloadFile(DownloadFileRequest.builder()
            .destination(local)
            .getObjectRequest((GetObjectRequest)GetObjectRequest.builder().bucket(bucket).key(key).build())
            .build()).completionFuture())
    }

    @Override
    void delete(Collection<String> keys) {
        for(List<String> batch in new ArrayList<String>(keys).collate(DELETE_BATCH_SIZE)) {
            List<ObjectIdentifier> ids = batch.collect { String key -> (ObjectIdentifier)ObjectIdentifier.builder().key(key).build() }
            DeleteObjectsResponse response = await(getClient().deleteObjects((DeleteObjectsRequest)DeleteObjectsRequest.builder()
                .bucket(bucket)
                .delete((Delete)Delete.builder().objects(ids).quiet(true).build())
                .build()))

            // Failures for individual objects do not cause an exception
            if(response.hasErrors())
                throw new IOException("Unable to delete ${response.errors().size()} objects from $id, eg: " +
                    "${response.errors()[0].key()}: ${response.errors()[0].message()}")
        }
    }

    @Override
    String remoteUploadCommand(String localPath, String key) {
        List<String> words = ['aws']
        if(endpoint)
            words.addAll(['--endpoint-url', StagingArea.shellQuote(endpoint)])
        words.addAll(['s3', 'cp', '--only-show-errors', StagingArea.shellQuote(localPath), StagingArea.shellQuote(toUrl(key))])
        return words.join(' ')
    }

    @Override
    String getRemoteTool() {
        return 'aws'
    }

    /**
     * @return  the region the bucket is in
     */
    String getBucketRegion() {
        String location = await(getClient().getBucketLocation(
            (GetBucketLocationRequest)GetBucketLocationRequest.builder().bucket(bucket).build())).locationConstraintAsString()

        // S3 has special names for its oldest regions
        if(!location)
            return 'us-east-1'
        if(location == 'EU')
            return 'eu-west-1'
        return location
    }

    @Override
    Map<String,String> getRemoteEnvironment() {
        Map<String,String> env = new LinkedHashMap<String,String>()
        env.AWS_REGION = region
        env.AWS_DEFAULT_REGION = region
        if(endpoint)
            env.AWS_ENDPOINT_URL = endpoint
        return env
    }

    synchronized S3AsyncClient getClient() {
        if(client == null) {
            S3AsyncClientBuilder builder = S3AsyncClient.builder()
                .credentialsProvider(credentials())
                .region(Region.of(region))
                .multipartEnabled(true) // a single request can't upload more than 5GB

            if(endpoint) {
                builder.endpointOverride(URI.create(endpoint))
                    .forcePathStyle(true)
                    // Not all S3 compatible stores support the checksums the SDK adds by default
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            }
            else
                builder.crossRegionAccessEnabled(true)

            client = builder.build()
        }
        return client
    }

    private synchronized S3TransferManager getTransferManager() {
        if(transferManager == null)
            transferManager = S3TransferManager.builder().s3Client(getClient()).build()
        return transferManager
    }

    private AwsCredentialsProvider credentials() {
        if(profile)
            return ProfileCredentialsProvider.create(profile)

        String accessKey = Utils.resolvePossibleAuthenticatedURL(Config.userConfig?.getOrDefault('accessKey', null))?.trim()
        String accessSecret = Utils.resolvePossibleAuthenticatedURL(Config.userConfig?.getOrDefault('accessSecret', null))?.trim()
        if(accessKey && accessSecret)
            return AwsCredentialSupport.staticCredentials(accessKey, accessSecret)

        return DefaultCredentialsProvider.builder().build()
    }

    /**
     * Wait for a request, throwing the exception that caused it to fail, if it did
     */
    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.join()
        }
        catch(CompletionException e) {
            throw e.cause ?: e
        }
    }
}
