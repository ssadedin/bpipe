package bpipe.staging

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

import groovy.test.GroovyAssert

import org.junit.After
import org.junit.Before
import org.junit.Test

import bpipe.Command
import bpipe.EventManager
import bpipe.PipelineError
import bpipe.PipelineEvent
import bpipe.PipelineFile
import bpipe.executor.AWSEC2CommandExecutor
import bpipe.executor.LocalCommandExecutor
import bpipe.layers.CommandLayer
import bpipe.layers.CommandLayers
import bpipe.layers.HostHooks
import bpipe.storage.LocalFileSystemStorageLayer

/**
 * Tests object store staging against a {@link LocalDirObjectStore}, running the generated
 * job shell with bash and the host hooks directly.
 */
class ObjectStoreStagingTest {

    File tmp

    File data

    File bucket

    File jobTmp

    LocalDirStagingArea area

    @Before
    void setup() {
        tmp = Files.createTempDirectory('bpipe-object-staging-test').toFile().canonicalFile
        data = new File(tmp, 'data')
        bucket = new File(tmp, 'bucket')
        jobTmp = new File(tmp, 'jobtmp')
        [data, bucket, jobTmp]*.mkdirs()
        area = new LocalDirStagingArea(name: 'store')
        area.configure([root: bucket.path, path: jobTmp.path])
        ObjectStoreTransfers.reset()
        LocalDirObjectStore.resetCounts()
    }

    @After
    void tearDown() {
        ObjectStoreTransfers.reset()
        LocalDirObjectStore.resetCounts()
        tmp.deleteDir()
    }

    PipelineFile file(String name, String content=null) {
        File f = new File(data, name)
        f.parentFile.mkdirs()
        if(content != null)
            f.text = content
        return new PipelineFile(f.path, new LocalFileSystemStorageLayer())
    }

    String key(PipelineFile f) {
        return area.keyFor(Paths.get(f.path).toAbsolutePath())
    }

    File object(PipelineFile f) {
        return new File(bucket, key(f))
    }

    /**
     * Plan a staged command and collect its hooks, as StagingProcessor does
     */
    Map stage(String command, List<PipelineFile> inputs, List<PipelineFile> outputs) {
        String stageDir = area.stageDir('1', '2')
        StagingPlanner.StagedCommand staged = StagingPlanner.stage(area, stageDir, command, inputs, outputs)
        CommandLayers layers = new CommandLayers()
        area.addHooks(staged.plan, layers)
        return [
            text: staged.command,
            plan: staged.plan,
            layers: layers,
            stageDir: new File(stageDir),
            command: new Command(id: '2', command: staged.command)
        ]
    }

    Map runJob(Map staged, List<String> shell = ['bash']) {
        Process p = new ProcessBuilder(shell).redirectErrorStream(true).start()
        p.outputStream.withWriter { it << ((CommandLayers)staged.layers).render((String)staged.text) }
        String output = p.inputStream.text
        return [exit: p.waitFor(), output: output]
    }

    /**
     * Run the whole cycle: host beforeStart, the job, host afterComplete
     *
     * @return the job result, with the exit code reported after the host hooks
     */
    Map runCycle(Map staged, List<String> shell = ['bash']) {
        HostHooks hooks = ((CommandLayers)staged.layers).hostHooks
        hooks.beforeStart((Command)staged.command)
        Map r = runJob(staged, shell)
        r.reported = hooks.afterComplete((Command)staged.command, (int)r.exit, new StringBuilder())
        return r
    }

    // ---------- paths and configuration ----------

    @Test
    void 'object keys mirror the canonical path under the prefix'() {
        Path p = Paths.get('/home/alice/project/../project/x.bam')
        assert area.keyFor(p) == 'bpipe/home/alice/project/x.bam'
        area.prefix = '/runs/2026/'
        assert area.keyFor(p) == 'runs/2026/home/alice/project/x.bam'
        area.prefix = ''
        assert area.keyFor(p) == 'home/alice/project/x.bam'

        String stageDir = area.stageDir('9', '4')
        assert stageDir.startsWith(jobTmp.path + '/bpipe-')
        assert area.stagedInputPath(stageDir, p) == new File(bucket, 'home/alice/project/x.bam').path
        assert area.stagedOutputPath(stageDir, p) == stageDir + '/home/alice/project/x.bam'
    }

    @Test
    void 's3 areas are configured from the stagingAreas block'() {
        S3StagingArea s3 = (S3StagingArea)StagingAreas.create('s', [s: [
            type: 's3', bucket: 'my-bucket', region: 'ap-southeast-2', prefix: '/scratch/runs/',
            path: '/mnt/local', cleanup: false, endpoint: 'http://localhost:9000', profile: 'staging'
        ]])
        S3ObjectStore store = (S3ObjectStore)s3.store
        assert store.bucket == 'my-bucket'
        assert store.region == 'ap-southeast-2'
        assert store.profile == 'staging'
        assert s3.prefix == 'scratch/runs'
        assert s3.path == '/mnt/local'
        assert !s3.cleanup
        assert s3.stagedInputPath('/x', Paths.get('/data/a.bam')) == 's3://my-bucket/scratch/runs/data/a.bam'
        assert store.id == 'http://localhost:9000/my-bucket'
        assert store.remoteUploadCommand('/mnt/local/o b.txt', 'k/o b.txt') ==
            "aws --endpoint-url 'http://localhost:9000' s3 cp --only-show-errors '/mnt/local/o b.txt' 's3://my-bucket/k/o b.txt'"
        assert store.remoteEnvironment == [AWS_REGION: 'ap-southeast-2', AWS_DEFAULT_REGION: 'ap-southeast-2', AWS_ENDPOINT_URL: 'http://localhost:9000']

        S3StagingArea defaults = (S3StagingArea)StagingAreas.create('s', [s: [type: 's3', bucket: 'b']])
        assert defaults.prefix == 'bpipe'
        assert defaults.path == '/tmp'
        assert defaults.cleanup
        assert ((S3ObjectStore)defaults.store).remoteUploadCommand('/tmp/x', 'k') == "aws s3 cp --only-show-errors '/tmp/x' 's3://b/k'"
        assert !((S3ObjectStore)defaults.store).remoteEnvironment.containsKey('AWS_ENDPOINT_URL')

        try {
            StagingAreas.create('s', [s: [type: 's3']])
            assert false : 'expected missing bucket to be reported'
        }
        catch(PipelineError e) {
            assert e.message.contains('must have a bucket')
        }
    }

    @Test
    void 'inputs are read from the store and outputs written on the job host'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        Map staged = stage("cat $input > $output", [input], [output])

        assert staged.text == "cat ${object(input)} > ${staged.stageDir}${output.path}"

        CommandLayers layers = (CommandLayers)staged.layers
        assert layers.getHooks(CommandLayer.JOB)*.name == ['staging:store']
        assert layers.getHooks(CommandLayer.INNER)*.name == ['staging:store']
        assert layers.getHooks(CommandLayer.INNER)[0].pre.contains("export TEST_STORE_ROOT='${bucket.path}'")
        assert layers.mounts == [staged.stageDir.path] as Set
        assert layers.hostHooks.hooks*.name == ['staging area store']
    }

    // ---------- the full cycle ----------

    @Test
    void 'successful command reads inputs from the store and its outputs are returned'() {
        for(List<String> shell in [['bash'], ['bash', '-e'], ['sh', '-e']]) {
            PipelineFile input = file('in.txt', 'hello')
            PipelineFile index = file('in.txt.idx', 'index')
            PipelineFile output = file('results/out.txt')
            Map staged = stage("echo \"reading \$TEST_STORE_ROOT\"; cat $input > $output", [input], [output])

            Map r = runCycle(staged, shell)

            assert r.exit == 0 : "$shell: $r.output"
            assert r.reported == 0
            assert r.output.contains("reading ${bucket.path}") : 'store environment should be exported to the command'
            assert object(input).text == 'hello'
            assert object(index).text == 'index' : 'companion should be uploaded with the input'
            assert new File(output.path).text == 'hello'
            assert !staged.stageDir.exists() : 'stage directory should be removed'
            assert !new File(output.path + '.bpipe-download').exists()
            new File(output.path).delete()
        }
    }

    @Test
    void 'failed command keeps its exit code and nothing is returned'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        Map staged = stage("cat $input > $output\nexit 3", [input], [output])

        Map r = runCycle(staged)

        assert r.exit == 3
        assert r.reported == 3
        assert !object(output).exists() : 'output of a failed command should not be uploaded'
        assert !new File(output.path).exists()
        assert LocalDirObjectStore.downloaded.isEmpty()
        assert !staged.stageDir.exists()
    }

    @Test
    void 'failure to upload an output on the job host fails the command'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out/out.txt')

        // The object's directory cannot be created
        File blocker = object(output).parentFile
        blocker.parentFile.mkdirs()
        blocker.text = 'not a directory'

        Map r = runCycle(stage("cat $input > $output", [input], [output]))
        assert r.exit == 1 : r.output
        assert r.output.contains('Bpipe staging: failed to upload output')
        assert !new File(output.path).exists()
    }

    @Test
    void 'a missing upload tool on the job host fails before the command runs'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        ((LocalDirObjectStore)area.store).remoteTool = 'no-such-upload-tool'

        Map r = runCycle(stage("echo COMMAND RAN; cat $input > $output", [input], [output]))
        assert r.exit == 1 : r.output
        assert r.output.contains("the 'no-such-upload-tool' command was not found on the job host")
        assert !r.output.contains('COMMAND RAN')
    }

    // ---------- executors ----------

    Command configured(Map config) {
        return new Command(id: '2', name: 'align', command: 'true', rawProcessedConfig: config)
    }

    @Test
    void 'the transfer option is turned off for commands staged in an object store'() {
        Command command = configured(transfer: true)
        area.prepare(command, null)
        assert command.processedConfig.transfer == false

        command = configured([:])
        area.prepare(command, null)
        assert !command.processedConfig.containsKey('transfer')
    }

    @Test
    void 'new EC2 instances need an instance profile to use an S3 area'() {
        StagingArea s3 = StagingAreas.create('s', [s: [type: 's3', bucket: 'b']])
        AWSEC2CommandExecutor ec2 = new AWSEC2CommandExecutor()

        PipelineError e = GroovyAssert.shouldFail(PipelineError) { s3.prepare(configured([:]), ec2) }
        assert e.message.contains('no instanceProfile is configured')
        assert e.message.contains('align')

        s3.prepare(configured(instanceProfile: 'p'), ec2)
        s3.prepare(configured(instanceId: 'i-1'), ec2) // existing instance: may already have a profile
        s3.prepare(configured([:]), new LocalCommandExecutor())
    }

    /**
     * @return what is printed when a command using the bucket is about to transfer files
     */
    String regionWarning(String bucket, String bucketRegion, Map config, String endpoint=null) {
        S3StagingArea s3 = new S3StagingArea(name: 's')
        S3ObjectStore store = new S3ObjectStore() {
            String getBucketRegion() {
                if(bucketRegion == null)
                    throw new IllegalStateException('access denied')
                return bucketRegion
            }
        }
        store.bucket = bucket
        store.region = 'us-east-1'
        store.endpoint = endpoint
        s3.store = store
        PrintStream old = System.out
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        System.out = new PrintStream(out, true)
        try {
            s3.beforeTransfer(configured(config))
            s3.beforeTransfer(configured(config))
        }
        finally {
            System.out = old
        }
        return out.toString()
    }

    @Test
    void 'a bucket in another region than the command gives one warning'() {
        String warning = regionWarning('w1', 'eu-west-1', [region: 'ap-southeast-2'])
        assert warning.count('WARNING') == 1
        assert warning.contains('w1 is in region eu-west-1') && warning.contains('run in ap-southeast-2')

        assert regionWarning('w2', 'eu-west-1', [:]).contains('run in us-east-1')
        assert !regionWarning('w3', 'eu-west-1', [region: 'eu-west-1'])
        assert !regionWarning('w4', null, [region: 'eu-west-1']) : 'not being able to check is not an error'
        assert !regionWarning('w5', 'eu-west-1', [region: 'us-east-1'], 'http://localhost:1')
    }

    @Test
    void 'failure to download an output fails the command'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        LocalDirObjectStore.failDownloads = true

        Map r = runCycle(stage("cat $input > $output", [input], [output]))
        assert r.exit == 0
        assert r.reported == 1
        assert !new File(output.path).exists()
    }

    @Test
    void 'failure to upload an input stops the command starting'() {
        PipelineFile input = file('in.txt', 'hello')
        Map staged = stage("cat $input", [input], [])
        LocalDirObjectStore.failUploads = true
        try {
            ((CommandLayers)staged.layers).hostHooks.beforeStart((Command)staged.command)
            assert false : 'expected upload failure'
        }
        catch(PipelineError e) {
            assert e.message.contains('staging area store failed: Simulated upload failure')
        }
    }

    @Test
    void 'an output the command did not create is not returned, even if left in the store'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        PipelineFile missing = file('missing.txt')

        // Left by an earlier run
        object(missing).parentFile.mkdirs()
        object(missing).text = 'stale'

        Map r = runCycle(stage("cat $input > $output; echo $missing > /dev/null", [input], [output, missing]))
        assert r.reported == 0 : r.output
        assert new File(output.path).text == 'hello'
        assert !new File(missing.path).exists()
    }

    // ---------- deduplication ----------

    @Test
    void 'up to date objects are not uploaded again'() {
        PipelineFile input = file('in.txt', 'hello')
        Path path = Paths.get(input.path)

        ObjectStoreTransfers.upload(area.store, path, key(input))
        ObjectStoreTransfers.upload(area.store, path, key(input))
        assert LocalDirObjectStore.uploaded.size() == 1

        // A new run checks the object's metadata
        ObjectStoreTransfers.reset()
        ObjectStoreTransfers.upload(area.store, path, key(input))
        assert LocalDirObjectStore.uploaded.size() == 1

        // A changed file is uploaded again
        new File(input.path).text = 'changed'
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() + 5000))
        ObjectStoreTransfers.upload(area.store, path, key(input))
        assert LocalDirObjectStore.uploaded.size() == 2
        assert object(input).text == 'changed'
    }

    @Test
    void 'commands sharing an input upload it once'() {
        PipelineFile input = file('ref.fa', 'ACGT')
        ExecutorService pool = Executors.newFixedThreadPool(4)
        try {
            List<Future> futures = (1..4).collect {
                pool.submit({ -> ObjectStoreTransfers.upload(area.store, Paths.get(input.path), key(input)) } as Callable)
            }
            futures*.get()
        }
        finally {
            pool.shutdown()
        }
        assert LocalDirObjectStore.uploaded == [key(input)]
    }

    @Test
    void 'a returned output is not uploaded again when a later command reads it'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        runCycle(stage("cat $input > $output", [input], [output]))
        assert LocalDirObjectStore.uploaded == [key(input)]

        PipelineFile second = file('second.txt')
        runCycle(stage("cat $output > $second", [output], [second]))
        assert LocalDirObjectStore.uploaded == [key(input)] : 'the downloaded output already matches its object'
        assert new File(second.path).text == 'hello'
    }

    // ---------- cleanup ----------

    void finish(boolean succeeded) {
        EventManager.instance.notifyListeners(PipelineEvent.FINISHED, 'finished', [result: succeeded])
    }

    @Test
    void 'objects used by the run are deleted when the pipeline succeeds'() {
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        runCycle(stage("cat $input > $output", [input], [output]))
        assert object(input).exists()
        assert object(output).exists()

        finish(false)
        assert object(input).exists() : 'objects are kept after a failure for reuse'

        runCycle(stage("cat $input > $output", [input], [output]))
        finish(true)
        assert !object(input).exists()
        assert !object(output).exists()
    }

    @Test
    void 'objects are kept when cleanup is disabled'() {
        area.configure([root: bucket.path, path: jobTmp.path, cleanup: false])
        PipelineFile input = file('in.txt', 'hello')
        PipelineFile output = file('out.txt')
        runCycle(stage("cat $input > $output", [input], [output]))
        finish(true)
        assert object(input).exists()
        assert object(output).exists()
    }
}
