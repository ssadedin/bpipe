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
package bpipe.executor

import java.nio.file.Path
import java.util.logging.Logger

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.ec2.Ec2Client
import software.amazon.awssdk.services.ec2.Ec2ClientBuilder
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse
import software.amazon.awssdk.services.ec2.model.Ec2Exception
import software.amazon.awssdk.services.ec2.model.IamInstanceProfileSpecification
import software.amazon.awssdk.services.ec2.model.Instance
import software.amazon.awssdk.services.ec2.model.InstanceMetadataOptionsRequest
import software.amazon.awssdk.services.ec2.model.InstanceType
import software.amazon.awssdk.services.ec2.model.Reservation
import software.amazon.awssdk.services.ec2.model.ResourceType
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest
import software.amazon.awssdk.services.ec2.model.RunInstancesResponse
import software.amazon.awssdk.services.ec2.model.StartInstancesRequest
import software.amazon.awssdk.services.ec2.model.Tag
import software.amazon.awssdk.services.ec2.model.TagSpecification
import software.amazon.awssdk.services.ec2.model.TerminateInstancesRequest

import bpipe.Command
import bpipe.CommandStatus
import bpipe.aws.AwsCredentialSupport
import bpipe.Config
import bpipe.ExecutedProcess
import bpipe.PipelineError
import bpipe.PipelineFile
import bpipe.Runner
import bpipe.Utils
import bpipe.storage.StorageLayer
import groovy.transform.CompileStatic
import groovy.transform.ToString


/**
 * An executor that runs commands by starting AWS EC2 images
 */
@ToString(includeNames=true, excludes=['runningCommand','remoteErrorPath','exitFile'])
class AWSEC2CommandExecutor extends CloudExecutor {
    
    public static final long serialVersionUID = 0L

    static final Logger log = Logger.getLogger('AWSEC2CommandExecutor')
    
    /**
     * Path to pem file containing the key pair to use for SSH access to instances
     * <p>
     * This is a required configuration parameter
     */
    String keypair
    
    /**
     * The public DNS hostname of the instance, once acquired
     */
    String hostname
    
    /**
     * The SSH user that should be used for executing commands
     */
    String user 
    
    /**
     * if a command is executing on the remote instance, its process id is stored here
     */
    String processId
    
    /**
     * Id to distinguish separate pipelines
     */
    String pipelineId
    
    /**
     * Not used yet: the working directory to run commands in on the remote instance
     */
    String workingDirectory = 'work'
    
    /**
     * The command that was launched
     */
    String runningCommand
    
    /**
     * Portable /dev/null device
     */
    String nullDevice = System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null";

    protected transient Ec2Client ec2

    transient List<Process> logsProcesses
    
    /**
     * Tracks contact with the instance across status probes: see {@link ProbeHealth}
     */
    protected transient ProbeHealth probeHealthTracker
    
    boolean autoShutdown = true

    boolean autoStop = false
    
    /**
     * Mounted storage associated with this executor or null if no storage associated
     */
    StorageLayer storage
    
    public AWSEC2CommandExecutor() {
        super()
    }
    
    @Override
    public void reconnect(Appendable outputLog, Appendable errorLog) {
        
        File jobDir = this.getJobDir(commandId)
        
        File stdOut = new File(jobDir,"cmd.out")
        File stdErr = new File(jobDir,"cmd.err")
        
        [
            [ remote: remoteOutputPath,  local: stdOut, logger: outputLog ],
            [ remote: remoteErrorPath,  local: stdErr, logger: errorLog ],
        ].each { conn ->
            
            List<String> sshCommand = ["ssh","-oStrictHostKeyChecking=no", "-oUserKnownHostsFile=" + nullDevice, "-oLogLevel=ERROR", "-i", keypair, user + '@' +hostname, "tail -f -n 0 -c +${conn.local.length()} -n 1 ${conn.remote}"]*.toString()

            log.info "Connecting logs to $conn.local via ${sshCommand.join(' ')}"
            ProcessBuilder pb = new ProcessBuilder(sshCommand)
            pb.redirectOutput(conn.local)
              .redirectError(conn.local)

            def logsProcess = pb.start()
            forward(conn.local, conn.logger) 
        }
    }
    
    @Override
    public String status() {
        
        if(acquiring)
            return CommandStatus.WAITING
        else
        if(finished) 
            return CommandStatus.COMPLETE
        else
        if(instanceId && processId == null) {
            return CommandStatus.WAITING
        }
        else
        if(processId != null) {
            return probeStatus()
        }
        else
            assert false // I think this shouldn't happen
    }
    
    /**
     * Probe the instance over ssh to find out whether the command has written its exit file.
     * <p>
     * Synchronized so that concurrent callers of {@link #status()} (there are several) cannot
     * both observe completion and both run {@link #cleanup()} (terminating the instance twice).
     * The cost is that a caller may wait for one in-flight probe (bounded by its 10s timeout).
     * <p>
     * See {@link ProbeHealth} for how failures to contact the instance are treated.
     */
    private synchronized String probeStatus() {
        
        if(finished) // another thread may have completed us while we waited for the lock
            return CommandStatus.COMPLETE
        
        log.info "Checking Exit code for ${commandId}"
        
        ProbeHealth health = probeHealth()
        ProbeHealth.Verdict verdict
        try {
            ExecutedProcess probe = ssh("date > /tmp/${commandId}.bpipecheck ;  if [ -e ${exitFile} ]; then exit \$(head -n 1 ${exitFile}); fi; exit ${ProbeHealth.STILL_RUNNING_EXIT_CODE};", 
                execOptions: [throwOnError:false, out: System.out, err: new StringBuilder(), timeout: 10000]
            )
            verdict = health.interpret(probe)
        }
        catch(Exception e) {
            verdict = health.interpret(null, e)
        }
        
        log.info "Probe of command $commandId on $instanceId: $verdict"
        
        switch(verdict.state) {
            case ProbeHealth.State.RUNNING:
                if(verdict.message && health.consecutiveFailures == 1)
                    System.err.println "WARNING: unable to contact AWS instance $instanceId ($hostname) to check on command $commandId: will keep trying ($verdict.message)"
                return CommandStatus.RUNNING
                
            case ProbeHealth.State.EXITED:
                this.exitCode = verdict.exitCode
                log.info "Probe of $this returned exit code $exitCode"
                break
                
            case ProbeHealth.State.UNREACHABLE:
                // Ask EC2 what happened, purely so the error says whether the instance is gone 
                // or whether it is alive but we just can't reach it
                String instanceState = queryInstanceStateQuietly()
                String msg = "Unable to contact AWS instance $instanceId ($hostname) for command $commandId " +
                             "(instance state according to EC2: $instanceState): treating command as failed. $verdict.message"
                log.severe msg
                System.err.println "ERROR: $msg"
                this.exitCode = -1
                break
        }

        this.finished = true
        cleanup()
        return CommandStatus.COMPLETE
    }
    
    /**
     * The probe health tracker is created lazily, and is transient: see {@link ProbeHealth}
     * for why. Not named as a getter so it does not appear as a property (eg: in toString).
     */
    private synchronized ProbeHealth probeHealth() {
        if(probeHealthTracker == null)
            probeHealthTracker = ProbeHealth.fromConfig(command?.rawProcessedConfig)
        return probeHealthTracker
    }
    
    /**
     * @return  the EC2 state name of this executor's instance (eg: running, terminated), 
     *          or a description of why it could not be determined. Never throws.
     */
    private String queryInstanceStateQuietly() {
        try {
            if(ec2 == null)
                this.createClient(this.command.getConfig(this.command.inputs))
            List<Instance> instances = (List<Instance>)describeInstance().reservations().collectMany { it.instances() }.flatten()
            Instance instance = instances.find { it.instanceId() == instanceId }
            return instance ? instance.state().name().toString() : 'not found'
        }
        catch(Exception e) {
            log.info "Unable to query state of instance $instanceId: $e"
            return "unknown ($e.message)"
        }
    }
    
    void disconnectLogs() {
    }
    
    
    @Override
    public void stop() {
    }
    
    @Override
    public void cleanup() {
        this.logsProcesses?.each { logsProcess ->
            if(logsProcess) {
                logsProcess.destroy()
                logsProcess = null
            }
        }
        
        // Must be done before termination to get cloud output files back
        super.cleanup()
        
        if(autoStop) {
            // by shutting down this way, the instance will live long enough that the user can log in to debug something
            // or otherwise capture the state
            log.info "Stopping instance $instanceId because autoShutdown=$autoShutdown and autoStop=$autoStop"
            // Guarded: we may be cleaning up precisely because the instance is unreachable,
            // and an ssh failure here must not escape from status()
            try {
                this.ssh("sudo shutdown +5")
            }
            catch(Exception e) {
                log.warning "Unable to schedule shutdown of instance $instanceId: $e"
            }
        }
        else
        if(autoShutdown) {
            if(instanceId) {
                log.info "Terminating instance $instanceId for executor $this"
                
                if(ec2 == null) {
                    this.createClient(this.command.getConfig(this.command.inputs))
                }
                
                ec2.terminateInstances(TerminateInstancesRequest.builder().instanceIds(instanceId).build())
            }
        }
        else {
            log.info "Instance $instanceId will not be terminated because autoShutdown = $autoShutdown"
        }
    }
    
    @Override
    public String localPath(String storageName) {
        return '.';
    }
    
    @Override
    public void mountStorage(StorageLayer storage) {
    }

    @Override
    public String statusMessage() {
        return "${runningCommand?:'pending command'} running on AWSEC2 instance $instanceId ($hostname)" + (probeHealthTracker?.statusSuffix ?: '');
    }

    @Override
    public List<String> getIgnorableOutputs() {
        // TODO Auto-generated method stub
        return null;
    }
    
    @CompileStatic
    protected void createClient(Map config) {
        
        validateConfig(config)
             
        this.keypair = config.keypair
        this.user = config.user
             
        // accessKey / accessSecret may be URL objects (eg: accessKey = new URL('https://...')),
        // in which case the values are retrieved from the URL each time a client is created
        AwsCredentialsProvider credentials = AwsCredentialSupport.staticCredentials(
            Utils.resolvePossibleAuthenticatedURL(config.accessKey)?.trim(),
            Utils.resolvePossibleAuthenticatedURL(config.accessSecret)?.trim()
        )
        
        Ec2ClientBuilder ec2Builder = Ec2Client.builder()
            .credentialsProvider(credentials)
            .region(Region.of((String)config.region))

        // An EC2 compatible API other than the region's default (eg: LocalStack)
        if(config.containsKey('ec2Endpoint'))
            ec2Builder.endpointOverride(URI.create(String.valueOf(config.ec2Endpoint)))

        ec2 = ec2Builder.build()
    }

    /**
     * Check that the config contains all required keys and where optional sources of information
     * are available (eg: environment variables) apply these to the config object.
     * 
     * @param config    config object to validate
     */
    private void validateConfig(Map config) {
        if(!config.containsKey('accessKey')) {
            if(Config.userConfig.containsKey('accessKey'))
                config.accessKey = Config.userConfig.accessKey
            else
            if(config.containsKey('profile')) {
                bpipe.executor.AWSCredentials credsInstance = bpipe.executor.AWSCredentials.getTheInstance()
                Map keyInfo = credsInstance.keys[config.profile]
                if(keyInfo == null) {
                    throw new PipelineError("Profile $config.profile was not found in the aws credentials file loaded from $credsInstance.credentialsFile")
                }
                config.accessKey = keyInfo.access_key_id
                config.accessSecret = keyInfo.secret_access_key
            }
            else
            if(System.getenv('AWS_ACCESS_KEY_ID'))
                config.accessKey = System.getenv('AWS_ACCESS_KEY_ID')
            else
                throw new Exception('AWSEC2 executor requires the accessKey or profile configuration setting, or to have AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY environment variables set')
        }

        if(!config.containsKey('accessSecret'))  {
            if(Config.userConfig.containsKey('accessSecret'))
                config.accessSecret = Config.userConfig.accessSecret
            else
                if(System.getenv('AWS_SECRET_ACCESS_KEY'))
                    config.accessSecret = System.getenv('AWS_SECRET_ACCESS_KEY')
                else
                    throw new Exception('AWSEC2 executor requires the accessSecret configuration setting')
        }

        if(!config.containsKey('keypair'))
            throw new Exception('AWSEC2 executor requires the keypair configuration setting. Please set this to the path to the PEM file to allow SSH access to your instances')

        if(!config.containsKey('user'))
            throw new Exception('AWSEC2 executor requires the user configuration setting. Please set this to the id of the user that should be used for SSH commands in your image')

        if(!config.containsKey('region')) 
            throw new Exception('AWSEC2 executor requires the region configuration setting. Please set this to the region in which you would like your instances to launch.')            
     }
    
    @CompileStatic
    @Override
    public void acquireInstance(Map config, String image, String id) {
        
        this.autoShutdown = config.getOrDefault('autoShutdown', this.autoShutdown)
        this.autoStop = config.getOrDefault('autoStop', this.autoStop)
        
        createClient(config)
        
        RunInstancesRequest runInstancesRequest = createRunInstancesRequest(config, image)
        RunInstancesResponse result

        List<String> retryErrorCodes = [ "InsufficientInstanceCapacity", "VcpuLimitExceeded", "RequestLimitExceeded" ]
        try {
            result = this.ec2.runInstances(runInstancesRequest)
        }
        catch(Ec2Exception ex) {
            String errorCode = ex.awsErrorDetails()?.errorCode()
            if(!(errorCode in retryErrorCodes))
                throw ex
            else
                throw new CapacityTemporarilyUnavailableException("Unable to acquire instance for job $id (image=$image, instanceType=${runInstancesRequest.instanceTypeAsString()}) due to $errorCode", ex)
        }

        boolean isPublicIp = config.getOrDefault('publicIp', true)
        this.instanceId = result.instances()[0].instanceId()
        this.hostname = queryHostName(isPublicIp)
        
        log.info "Instance $instanceId started with host name $hostname"
    }

    /**
     * Create the request that launches an instance for the command, from its configuration
     */
    @CompileStatic
    protected RunInstancesRequest createRunInstancesRequest(Map config, String image) {

        String nameTag = "${command.name}-${Config.config.pid}-${command.id}"
        if(config.containsKey('nameTagPrefix')) {
            nameTag = (String)config.nameTagPrefix + nameTag
        }
        
        RunInstancesRequest.Builder runBuilder = RunInstancesRequest.builder()
                .imageId(image)
                .minCount(1)
                .maxCount(1)
                .keyName(new File(keypair).name.replaceAll('.pem$',''))
                .tagSpecifications(
                    TagSpecification.builder()
                        .resourceType(ResourceType.INSTANCE)
                        .tags(Tag.builder().key('Name').value(nameTag).build())
                        .build()
                )

        InstanceType instanceType = InstanceType.T1_MICRO
        if(config.containsKey('instanceType')) {
            try {
                instanceType = InstanceType.fromValue((String)config.instanceType)
                runBuilder.instanceType(instanceType)
            }
            catch(Exception e) {
                log.info("Instance type $config.instanceType for $command.name was not a recognised instance type")
                runBuilder.instanceType((String)config.instanceType)
            }
        }

        InstanceMetadataOptionsRequest metadataOptions = createMetadataOptions(config)
        if(metadataOptions != null)
            runBuilder.metadataOptions(metadataOptions)

        if(config.containsKey('securityGroup')) {
            runBuilder.securityGroups((String)config.securityGroup)
        }         
        if(config.containsKey('securityGroupId')) {
            runBuilder.securityGroupIds((String)config.securityGroupId)
        }
        if(config.containsKey('subnetId')) {
            runBuilder.subnetId((String)config.subnetId)
        }
        
        if(config.containsKey('instanceProfile'))
            runBuilder.iamInstanceProfile(IamInstanceProfileSpecification.builder().name((String)config.instanceProfile).build())
            
        def userData = resolveUserData(config)
        if(userData)
            runBuilder.userData(userData)

        return runBuilder.build()
    }

    /**
     * Create options for the instance metadata service, setting only those that are configured
     * or needed, so that the defaults of the image or AWS account apply to the others
     *
     * @return  the options, or null if there are none to set
     */
    @CompileStatic
    private InstanceMetadataOptionsRequest createMetadataOptions(Map config) {

        Object imdsv2 = config.getOrDefault('imdsv2', null)

        // A container on docker's bridge network is one hop further from the metadata
        // service, so with the default limit of 1 its tools can't get the credentials
        // of the instance profile
        Object hopLimit = config.getOrDefault('metadataHopLimit', config.get('container') ? 2 : null)

        if(imdsv2 == null && hopLimit == null)
            return null

        InstanceMetadataOptionsRequest.Builder options = InstanceMetadataOptionsRequest.builder()
        if(imdsv2 != null)
            options.httpTokens(imdsv2 ? 'required' : 'optional')
        if(hopLimit != null)
            options.httpPutResponseHopLimit(hopLimit as Integer)
        return options.build()
    }
    
    /**
     * Check the given config for elements that would require user data to be set. These include
     * an explicit init script, or alternatively, a walltime which is implemented through a shutdown
     * command that is set as an init script
     * 
     * @param config
     * @return  base 64 encoded user data
     */
    @CompileStatic
    String resolveUserData(Map config) {
        List<String> initScriptParts = []
        if(config.containsKey('walltime')) {
            // Walltime expressed in hh:mm:ss form
            // But we need it in minutes
            List<Integer> timeParts = ((String)config.walltime).tokenize(':')*.toInteger()
            int minutes = timeParts.size()==3 ? (timeParts[0] * 60 + timeParts[1]) : timeParts[0]
            log.info "Calculated $minutes shutdown minutes from walltime $config.walltime"
            initScriptParts.add("shutdown -h +$minutes".toString())
        }
        
        if(config.containsKey('initScript')) {
            initScriptParts.add((String)config['initScript'])
        }
        
        if(initScriptParts) {
            final String script = '#!/bin/bash\n' + initScriptParts.join('\n') + '\n'
            final String userData = script.bytes.encodeBase64()
            log.info "Resolved init script for $command.name as userData:\n\n$script"
            return userData
        }         
        else {
            return null
        }
    }
    
    @CompileStatic
    void connectInstance(Map config) {

        this.autoShutdown = config.getOrDefault('autoShutdown', this.autoShutdown)
        boolean isPublicIp = config.getOrDefault('publicIp', true)
        
        createClient(config)

        DescribeInstancesResponse dir = describeInstance()
        if(dir.reservations().isEmpty())
            throw new PipelineError("Pre-specified EC2 instance $instanceId is not available / has no reservations in your EC2 account")
            
        List<Instance> instances = (List<Instance>)dir.reservations().collectMany { it.instances() }.flatten()

        log.info "Found ${instances.size()} instances for instanceid $instanceId"
        
        Instance instance = instances.find { it.state().name().toString() == "running" }
        if(instance == null) {
            instance = instances.find { it.state().name().toString() == "stopped" }
            if(!instance) {
                throw new PipelineError("AWS EC2 executor was configured to use instance $instanceId, but this instance does not exist in stopped or running state")
            }
            
            startStoppedInstance(instance.instanceId())
        }

        assert this.instanceId
        this.hostname = queryHostName(isPublicIp)
        log.info "Resolved hostname $hostname for instance $instanceId"
    }

    private startStoppedInstance(String instanceId) {
        StartInstancesRequest startInstancesRequest = StartInstancesRequest.builder().instanceIds(instanceId).build()
        ec2.startInstances(startInstancesRequest);

        Utils.waitWithTimeout(120000) {
            List<Instance> allInstances = (List<Instance>)describeInstance().reservations().collectMany { it.instances() }.flatten()

            Instance theInstance = allInstances.find { it.instanceId() == instanceId }

            if(theInstance.state().name().toString() == "running") {
                return true
            }

            Thread.sleep(10000)

            log.info("Waiting for instance $instanceId to be in running state (current state = $theInstance.state().name())")

            return null
        }
    }
    
    @CompileStatic
    protected String queryHostName(boolean isPublicIp) {
        String hostname = Utils.withRetries(8) {
            DescribeInstancesResponse result = describeInstance();
            for(Reservation reservation : result.reservations()) {
                Instance instance = reservation.instances().find { it.instanceId() == instanceId }
                if(isPublicIp) {
                    if(instance.publicDnsName()) {
                        return instance.publicDnsName()
                    }
                }
                else {
                    if(instance.privateDnsName()) {
                        // Client may not be able to resolve hostname for private subnet, so return the IP instead
                        return instance.privateIpAddress()
                    }
                }
            }
            
            log.info "Still waiting for $instanceId to have a hostname"
            throw new IllegalStateException('Instance does not have a host name yet')
        }
        
        if(!hostname)
            throw new IllegalStateException('Could not resolve DNS hostname/IP for instance ' + instanceId)
            
        return hostname
    }

    @CompileStatic
    private DescribeInstancesResponse describeInstance() {
        DescribeInstancesRequest request = DescribeInstancesRequest.builder().instanceIds(instanceId).build();
        return ec2.describeInstances(request)
    }

    @Override
    public void startCommand(Command command, Appendable outputLog, Appendable errorLog) {
        
        this.pipelineId = Config.config.pid
        
        assert this.instanceId != null
        
        this.commandId = command.id
        
        this.runningCommand = command.command
        
        this.command.save()
        
        File jobDir = this.getJobDir(commandId)
        
        String commandWorkDir = workingDirectory
        
        // When files are mirrored to the cloud instance, the working directory should be the
        // same as the local host
        if(command.processedConfig.getOrDefault('transfer',false)) {
            commandWorkDir = Runner.runDirectory
        }
        
        if(command.processedConfig?.containsKey('workingDirectory')) {
            commandWorkDir = command.processedConfig.workingDirectory
        }
        
        log.info "Working directory for command $command.id is $commandWorkDir"
        
        
        List<String> shell = command.shell ?: ['bash']

        File cmdFile = new File(jobDir, "cmd.sh")

        // Environment configured for the command: written to job.env on the instance (and
        // locally, as a record) and loaded at the start of the command's shell. The pipeline
        // tmp dir is used because it is mounted into docker containers on the instance.
        // Secrets likewise go to secrets.env, but are only ever in the private launch script
        // (see JobSecrets), never in cmd.sh or the log.
        String remoteEnvFile = new File(getPipelineTmpDir(), JobEnvironment.FILE_NAME).path
        String remoteSecretsFile = new File(getPipelineTmpDir(), JobSecrets.FILE_NAME).path
        String onMissing = "echo 1 > ${JobEnvironment.shellQuote(exitFile)}; exit 1"
        JobEnvironment.write(jobDir, command)
        String envWriter = JobEnvironment.remoteWriter(command, remoteEnvFile)
        String envLoader = envWriter ? JobEnvironment.loader(remoteEnvFile, onMissing) : ''
        String secretsWriter = JobSecrets.remoteWriter(command, remoteSecretsFile)
        String secretsLoader = secretsWriter ? JobSecrets.loader(remoteSecretsFile, onMissing) : ''

        String cmdHead = 
        """
            mkdir -p ${new File(exitFile).absoluteFile.parentFile.path}

            echo \$\$ | tee ${getPipelineTmpDir()}/$command.id

            sudo mkdir -p $commandWorkDir && sudo chown \$USER $commandWorkDir

            cd $commandWorkDir || { echo "Unable to change to expected working directory: $workingDirectory > /dev/stderr"; exit 1; }
        """.stripIndent() +
            envWriter

        String cmdTail =
        """
            nohup ${shell.join(' ')} <<'BPIPEEOF' > ${remoteOutputPath} 2> ${remoteErrorPath} &
        """.stripIndent() +
            envLoader +
            secretsLoader +
            command.command.stripIndent() +
        """
            echo \$? > ${exitFile}

            BPIPEEOF
        """.stripIndent()
        
        String cmdText = cmdHead + cmdTail

        cmdFile.text = cmdText
        
        log.info "Executing AWS wrapper command:\n\n=====\n$cmdText\n=======\n"
        
        List sshCommand = ["ssh","-oStrictHostKeyChecking=no", "-oUserKnownHostsFile=" + this.nullDevice, "-oLogLevel=ERROR", "-i", keypair, this.user + '@' + this.hostname,"bash"]

        log.info "Launching command saved in $cmdFile using: " + sshCommand.join(' ')
        
        File launchFile = secretsWriter ? JobSecrets.launchScript(jobDir, cmdHead + secretsWriter + cmdTail) : cmdFile
        try {
            ExecutedProcess proc = Utils.executeCommand([:], sshCommand) {
                redirectInput(launchFile)
            }

            waitForProcessIdInOutput(proc)
        }
        finally {
            if(launchFile != cmdFile)
                JobSecrets.deleteQuietly(launchFile)
        }
       
        this.acquiring = false
        
        this.reconnect(outputLog, errorLog)
    }
    
    @CompileStatic
    String getRemoteOutputPath() {
        "/tmp/bpipe-aws/$pipelineId/${commandId}.out"
    }
    
    @CompileStatic
    String getRemoteErrorPath() {
        "/tmp/bpipe-aws/$pipelineId/${commandId}.err"
    }
    
    @CompileStatic
    private void waitForProcessIdInOutput(final ExecutedProcess proc) {
        while(true) {
            if(!proc.out.toString().isEmpty()) {
                Thread.sleep(100)
                this.processId = proc.out.toString().trim().toInteger()
                log.info "Observed remote process id $processId for command $commandId"
                break
            }
            Thread.sleep(500)
        }
    }
    
    @CompileStatic
    String getExitFile() {
       "/tmp/bpipe-aws/$pipelineId/${commandId}.exit"
    }
    
    @Override
    @CompileStatic
    public ExecutedProcess ssh(Map options=[:], String cmd, Closure builder=null) {
        
        assert hostname != null && hostname != ""
        
        List sshOptions = []
        if(options?.timeout)
            sshOptions.add("-oConnectTimeout=10")

        if(options.verbose) {
            sshOptions.add("-vvv")
        }
        
        List<String> sshCommand = ["ssh","-oStrictHostKeyChecking=no", "-oUserKnownHostsFile=" + nullDevice, "-oLogLevel=ERROR", *sshOptions, "-i", keypair, user + '@' +hostname,cmd]*.toString()
        
        Map execOptions = [:]
        if(options.commandTimeout)
            execOptions.timeout = options.commandTimeout
           
        if(options.execOptions) {
            execOptions += (Map)options.execOptions
        } 

        return Utils.executeCommand((List<Object>)sshCommand, throwOnError: true, *:execOptions)
    }
    
    @Override
    @CompileStatic
    public void transferTo(List<PipelineFile> fileList) {
        assert hostname != null && hostname != ""

        // Calculate total size to transfer
        long totalBytes = fileList.sum { PipelineFile f ->
            f.toPath().toFile().length()
        } as long

        log.info "Starting transfer of ${totalBytes/1024/1024}MB to $hostname"
        long startTime = System.currentTimeMillis()

        Map<String,List<PipelineFile>> dirGroups = fileList.groupBy { it.toPath().toFile().absoluteFile.parentFile.absolutePath }

        List<String> outputDirs = (List<String>)command.outputs.groupBy {  PipelineFile output ->
            Path outputPath = output.toPath()
            outputPath.toAbsolutePath().parent.toString()
        }*.key

        List<String> allDirs = (dirGroups*.key + outputDirs).unique()

        log.info "Creating directories on $hostname : ${dirGroups*.key}"
        ssh('sudo mkdir -p ' + allDirs.join(' ') + ' && sudo chmod uga+rwx ' + allDirs.join(' ') )

        dirGroups.each { dir, dirFiles ->
            log.info "Transfer $dirFiles to $hostname ..."
            List sshCommand = [
                "rsync",
                "-r",
                "-e",
                "ssh -oStrictHostKeyChecking=no -oUserKnownHostsFile=${nullDevice} -oLogLevel=ERROR -i $keypair",
                *dirFiles*.toString(),
                user + '@' +hostname+':'+dir
            ]*.toString()
            Utils.executeCommand((List<Object>)sshCommand, throwOnError: true)
        }

        // Calculate and log transfer rate
        long endTime = System.currentTimeMillis()
        double elapsedSecs = (endTime - startTime)/1000.0
        double mbPerSec = (totalBytes/1024/1024)/elapsedSecs

        log.info sprintf("Transferred %.1fMB in %.1f seconds (%.1f MB/s) to $hostname for job $commandId", totalBytes/1024/1024, elapsedSecs, mbPerSec)
    }
   
    @Override
    @CompileStatic
    public void transferFrom(Map config, List<PipelineFile> fileList) {
        assert hostname != null && hostname != ""
        
        Map<String,List<PipelineFile>> dirGroups = fileList.groupBy { it.toPath().toAbsolutePath().parent.toString() }

        dirGroups.each { dir, dirFiles ->
            log.info "Transfer $dirFiles from $hostname ..."
//            String fileExpr = dirFiles.size()>1 ? "{${dirFiles*.name.join(',')}}" : dirFiles[0].name
            dirFiles.each { 
                def fileExpr = "$user@$hostname:$dir/$it.name"
                log.info("Transfer $fileExpr")
                List sshCommand = ["scp","-oStrictHostKeyChecking=no", "-oUserKnownHostsFile=" + nullDevice, "-oLogLevel=ERROR", "-i", keypair, fileExpr, dir]*.toString()
                Utils.executeCommand((List<Object>)sshCommand, throwOnError: true)        
            }
        }
    }

    @Override
    public void mountStorage(Map config) {
        def storageConfig = config.get('storage',null)
        if(storageConfig.is(null))
            return
//            throw new PipelineError("Please configure the storage attribute with a single value to use AWS")
            
        StorageLayer storage = StorageLayer.create(storageConfig)
        
        log.info "Created storage to run jobs in AWS: $storage"
        
        String mountCommand = storage.getMountCommand(this)
        
        log.info "Executing mount command for storage $storage: $mountCommand"
        
        ExecutedProcess p = this.ssh(mountCommand)
        
        log.info("Output from ssh mount command:  $p.out")
        log.info("Error output from ssh mount command: $p.err")

        // TODO: idea here is that certain things (eg: file transfer) need to behave differently depending
        // if storage is mounted or not
        this.storage = storage
    }
    

    final static String tmpDir = System.getProperty("java.io.tmpdir") 

    @CompileStatic
    File getPipelineTmpDir() {
        log.info "Using temp directory for pipeline $pipelineId from: " + tmpDir + " for command: $command"
        new File("$tmpDir/bpipe-aws/$pipelineId/${command?.id}")
    }
}
