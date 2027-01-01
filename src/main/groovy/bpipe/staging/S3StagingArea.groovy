package bpipe.staging

import java.util.concurrent.ConcurrentHashMap

import bpipe.Command
import bpipe.Config
import bpipe.PipelineError
import bpipe.executor.AWSEC2CommandExecutor
import bpipe.executor.CommandExecutor

import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Stages inputs in an S3 bucket, for commands whose tools read <code>s3://</code> URLs:
 * <pre>
 * stagingAreas {
 *     s3 {
 *         type = 's3'
 *         bucket = 'my-scratch-bucket'
 *         prefix = 'bpipe'          // optional key prefix (default 'bpipe')
 *         region = 'us-east-1'      // optional: default the region setting, AWS_REGION, then us-east-1
 *         path = '/tmp'             // optional: where outputs are written on the job host
 *         cleanup = true            // optional: delete objects when the pipeline succeeds
 *         profile = 'staging'       // optional: credentials profile for Bpipe's transfers
 *         endpoint = 'http://...'   // optional: an S3 compatible store
 *     }
 * }
 * </pre>
 * The job host needs the <code>aws</code> command line tool and credentials to write to the
 * bucket, and the command's tools need credentials to read from it.
 *
 * @see ObjectStoreStagingArea
 * @see S3ObjectStore
 */
@Log
@CompileStatic
class S3StagingArea extends ObjectStoreStagingArea {

    public static final long serialVersionUID = 0L

    @Override
    void configure(Map areaConfig) {
        super.configure(areaConfig)

        Object bucket = areaConfig.getOrDefault('bucket', null)
        if(!bucket)
            throw new PipelineError("The staging area '$name' has type s3, so it must have a bucket configured")

        String region = text(areaConfig.getOrDefault('region', null)
            ?: Config.userConfig?.getOrDefault('region', null)
            ?: System.getenv('AWS_REGION')
            ?: System.getenv('AWS_DEFAULT_REGION')
            ?: 'us-east-1')

        this.store = new S3ObjectStore(
            bucket: String.valueOf(bucket),
            region: region,
            endpoint: text(areaConfig.getOrDefault('endpoint', null)),
            profile: text(areaConfig.getOrDefault('profile', null))
        )
    }

    /**
     * Buckets already checked by {@link #beforeTransfer}, with the region they were checked against
     */
    private static final Set<String> checkedRegions = ConcurrentHashMap.newKeySet()

    /**
     * A new EC2 instance only has credentials for the bucket if it is given an instance profile
     */
    @Override
    void prepare(Command command, CommandExecutor executor) {
        super.prepare(command, executor)

        Map config = command.processedConfig
        if(executor instanceof AWSEC2CommandExecutor && !config.getOrDefault('instanceProfile', null) && !config.getOrDefault('instanceId', null))
            throw new PipelineError("Command $command.id ($command.name) uses the S3 staging area '$name' on a new EC2 instance, " +
                "but no instanceProfile is configured. Please set instanceProfile to an IAM role that can read and write the bucket " +
                "${((S3ObjectStore)store).bucket}, so that the instance can access the staged files")
    }

    /**
     * Warn (once) if the command runs in a different region to the bucket, which is slow and
     * is charged for. Not checked for S3 compatible stores, where regions have no such meaning.
     */
    @Override
    protected void beforeTransfer(Command command) {
        S3ObjectStore s3 = (S3ObjectStore)store
        if(s3.endpoint)
            return

        String commandRegion = text(command.rawProcessedConfig?.getOrDefault('region', null)) ?: s3.region
        if(!checkedRegions.add("$s3.bucket $commandRegion".toString()))
            return

        String bucketRegion
        try {
            bucketRegion = s3.bucketRegion
        }
        catch(Exception e) {
            log.info "Unable to check the region of bucket $s3.bucket (this needs the s3:GetBucketLocation permission): $e"
            return
        }

        if(bucketRegion != commandRegion) {
            String message = "WARNING: staging bucket $s3.bucket is in region $bucketRegion but commands using it run in $commandRegion: " +
                "transfers will be slower and may be charged for"
            log.warning message
            println message
        }
    }

    private static String text(Object value) {
        return value == null ? null : value.toString()
    }
}
