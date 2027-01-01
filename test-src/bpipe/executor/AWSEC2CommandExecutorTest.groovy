package bpipe.executor

import static org.junit.Assert.*


import org.junit.Before
import org.junit.BeforeClass

import java.util.function.LongSupplier

import bpipe.Command
import bpipe.CommandStatus
import bpipe.ExecutedProcess
import bpipe.CommandId
import bpipe.Utils

//import com.amazonaws.services.ec2.model.TerminateInstancesRequest
import org.junit.Test

class AWSEC2CommandExecutorTest {
    
    Map config  = [
            keypair : System.getProperty('bpipe.test.aws.keypair'),
            accessKey: System.getProperty('bpipe.test.aws.accessKey'),
            accessSecret: System.getProperty('bpipe.test.aws.accessSecret'),
            securityGroup: 'SSH',
            image: 'ami-0acb51609b44c296b',
            user: 'centos',
            region: 'ap-southeast-2'
   ]

    
    @BeforeClass
    static void before() {
        Utils.configureVerboseLogging()
    }

    @Test
    public void 'test acquire instance'() {
        
        if(config.keypair == null) {
            println "Skip because key is null: please set system properties to run this test"
            return
        }
        
        def awse = new AWSEC2CommandExecutor()
        
        awse.acquireInstance(config,'ami-0acb51609b44c296b',"1234")
        
        assert awse.instanceId != null
        
        Thread.sleep(2000)
        
        println "Terminating instance $awse.instanceId"
//        awse.ec2.terminateInstances(new TerminateInstancesRequest([awse.instanceId]))
    }
    
    @Test
    public void 'test start command'() {
        
        if(config.keypair == null) {
            println "Skip because key is null: please set system properties to run this test"
            return
        }
         
        def awse = new AWSEC2CommandExecutor()
        
        Command cmd = new Command(id:CommandId.newId(),command:'pwd', rawProcessedConfig:[:])
        
        StringBuilder output = new StringBuilder()
        awse.start(config, cmd, output, output)
        
        assert awse.ec2 != null
        assert awse.instanceId != null
        
        int exitCode = awse.waitFor()
        
        println "Finished waiting for command: exit code is $exitCode"
        
//        Thread.sleep(20000)
        
        assert exitCode == 0
        
        println "Terminating instance $awse.instanceId"
//        awse.ec2.terminateInstances(new TerminateInstancesRequest([awse.instanceId]))
    }
    
    
    @Test
    public void 'user data calculation'() {
        
        def awse = new AWSEC2CommandExecutor(command: new Command(name: 'test'))
        
        String userData = awse.resolveUserData(walltime:'12:00:00')
        assert userData : "should have user data when walltime is set"
        
        String result = new String(userData.decodeBase64(), 'utf-8')
        assert result.contains("shutdown -h +720")
        
        userData = awse.resolveUserData(walltime:'12:00')
        assert userData : "should have user data when walltime is set"
        result = new String(userData.decodeBase64(), 'utf-8')
        assert result.contains("shutdown -h +12")

        userData = awse.resolveUserData(walltime:'12:00', initScript: 'echo "hello world"')
        assert userData : "should have user data when walltime or initScript is set"
        result = new String(userData.decodeBase64(), 'utf-8')
        assert result.contains("shutdown -h +12")

        userData = awse.resolveUserData(initScript: 'echo "hello world"')
        assert userData : "should have user data when walltime or initScript is set"
        result = new String(userData.decodeBase64(), 'utf-8')
        assert !result.contains("shutdown")
        assert result.contains("hello world")
        
        userData = awse.resolveUserData([:])
        assert !userData : "should not have user data when neither walltime or initScript is set"

    }

    /**
     * Executor whose ssh() returns a scripted sequence of probe exit codes (or throws for null)
     */
    static class ScriptedProbeAWSExecutor extends AWSEC2CommandExecutor {
        List<Integer> probeExitCodes
        
        @Override
        public ExecutedProcess ssh(Map options=[:], String cmd, Closure builder=null) {
            Integer code = probeExitCodes.remove(0)
            if(code == null)
                throw new IOException('Simulated ssh I/O error')
            return new ExecutedProcess(exitValue: code, out: new StringBuilder(), err: new StringBuilder('Connection reset by peer'))
        }
    }
    
    ScriptedProbeAWSExecutor scriptedExecutor(List<Integer> codes, LongSupplier clock) {
        def awse = new ScriptedProbeAWSExecutor(probeExitCodes: codes, processId: '123', hostname: 'test.host', 
                                                instanceId: 'i-test', autoShutdown: false, commandId: 'cmd1')
        awse.probeHealthTracker = new ProbeHealth(60000L, clock)
        return awse
    }
    
    @Test
    void 'transient ssh failures while probing do not complete the command'() {
        long now = 0
        def awse = scriptedExecutor([192, 255, null, 255, 192, 7], { now } as LongSupplier)
        
        assert awse.status() == CommandStatus.RUNNING.name()
        4.times { 
            now += 5000
            assert awse.status() == CommandStatus.RUNNING.name()
        }
        assert awse.statusMessage().contains('i-test')
        assert !awse.finished
        
        assert awse.status() == CommandStatus.COMPLETE.name()
        assert awse.exitCode == 7
        assert awse.finished
    }
    
    @Test
    void 'command fails once instance unreachable beyond grace period'() {
        long now = 0
        def awse = scriptedExecutor([192, 255, 255], { now } as LongSupplier)
        
        assert awse.status() == CommandStatus.RUNNING.name()
        now += 30000
        assert awse.status() == CommandStatus.RUNNING.name()
        assert awse.statusMessage().contains('unreachable')
        now += 31000
        assert awse.status() == CommandStatus.COMPLETE.name()
        assert awse.exitCode == -1
        
        // Subsequent calls do not probe again
        assert awse.status() == CommandStatus.COMPLETE.name()
    }

    /**
     * @return the metadata options of the request to launch an instance with the given config
     */
    def metadataOptions(Map config) {
        def awse = new AWSEC2CommandExecutor(command: new Command(name: 'test', id: '1'), keypair: '/keys/test.pem')
        return awse.createRunInstancesRequest(config, 'ami-1').metadataOptions()
    }

    @Test
    void 'IMDSv2 is left to the image or account default unless configured'() {
        assert metadataOptions([:]) == null
        assert metadataOptions(container: [type: 'docker']).httpTokensAsString() == null

        assert metadataOptions(imdsv2: true).httpTokensAsString() == 'required'
        assert metadataOptions(imdsv2: false).httpTokensAsString() == 'optional'
    }

    @Test
    void 'containers can reach the instance metadata service'() {
        assert metadataOptions(container: [type: 'docker'], imdsv2: true).httpPutResponseHopLimit() == 2
        assert metadataOptions(container: [type: 'docker'], imdsv2: true).httpTokensAsString() == 'required'

        // Otherwise the default of the image or account applies
        assert metadataOptions(imdsv2: true).httpPutResponseHopLimit() == null

        assert metadataOptions(container: [type: 'docker'], metadataHopLimit: 3).httpPutResponseHopLimit() == 3
        assert metadataOptions(metadataHopLimit: 1).httpPutResponseHopLimit() == 1
    }

    @Test
    void 'instance types are sent as configured, even if the AWS SDK does not know them'() {
        def awse = new AWSEC2CommandExecutor(command: new Command(name: 'test', id: '1'), keypair: '/keys/test.pem')
        assert awse.createRunInstancesRequest([instanceType: 'm5.large'], 'ami-1').instanceTypeAsString() == 'm5.large'
        assert awse.createRunInstancesRequest([instanceType: 'z99.huge'], 'ami-1').instanceTypeAsString() == 'z99.huge'
        assert awse.createRunInstancesRequest([:], 'ami-1').instanceTypeAsString() == 't1.micro'
    }
}
