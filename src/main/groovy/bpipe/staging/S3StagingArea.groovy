package bpipe.staging

import bpipe.Config
import bpipe.PipelineError

import groovy.transform.CompileStatic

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

    private static String text(Object value) {
        return value == null ? null : value.toString()
    }
}
