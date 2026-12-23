package bpipe.notification

import bpipe.*

import groovy.util.logging.Log
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.text.Template

import java.util.Map
import jakarta.jms.Connection
import jakarta.jms.MessageProducer
import jakarta.jms.Session
import jakarta.jms.Queue
import jakarta.jms.TextMessage

import com.amazon.sqs.javamessaging.ProviderConfiguration
import com.amazon.sqs.javamessaging.SQSConnection
import com.amazon.sqs.javamessaging.SQSConnectionFactory

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient

@Log
class AWSSQSNotificationChannel extends JMSNotificationChannel {
    
    Queue queue
    
    Session session
    
    Connection connection
    
    Map config
    
    MessageProducer producer
    
    public AWSSQSNotificationChannel(Map config) {
        super(config)
    }
    
    void configureMessage(TextMessage msg, PipelineEvent event, Map<String, Object> model) {
        msg.setStringProperty('JMSXGroupID', 'bpipe.' + event.name())
        msg.setStringProperty('JMS_SQS_DeduplicationId', System.currentTimeMillis().toString())
    }

    Connection createConnection(Map config) {
        createSQSConnection(config)
    }

    static Connection createSQSConnection(Map config) {
        
        AwsCredentialsProvider credentialsProvider
        
        if(config.containsKey('accessKey')) {
            String accessKey = (String)config.accessKey
            if(accessKey == 'auto') {
                log.info("Using default AWS credentials provider chain for auto credentials")
                credentialsProvider = DefaultCredentialsProvider.create()
            }
            else {
                credentialsProvider = bpipe.aws.AwsCredentialSupport.staticCredentials(accessKey, (String)config.accessSecret)
            }
        }
        else 
        if(config.containsKey('profile')) {
            Map keyInfo = bpipe.executor.AWSCredentials.theInstance.keys[config.profile]
            if(keyInfo) {
                credentialsProvider = bpipe.aws.AwsCredentialSupport.staticCredentials(keyInfo.access_key_id, keyInfo.secret_access_key)
            }
            else 
             throw new IllegalStateException("Profile $config.profile for SQS connection could not be found in your AWS credentials file")
        }
        else
        if(System.getenv('AWS_SECRET_ACCESS_KEY')) {
            
            if(System.getenv('AWS_SESSION_TOKEN')) {
                AwsSessionCredentials sessionCredentials = AwsSessionCredentials.create(
                    System.getenv('AWS_ACCESS_KEY_ID'), 
                    System.getenv('AWS_SECRET_ACCESS_KEY'),
                    System.getenv('AWS_SESSION_TOKEN'))
                credentialsProvider = StaticCredentialsProvider.create(sessionCredentials)
                log.info("Using AWS SQS session credentials from environment")
            }
            else {
                credentialsProvider = bpipe.aws.AwsCredentialSupport.staticCredentials(
                    System.getenv('AWS_ACCESS_KEY_ID'),
                    System.getenv('AWS_SECRET_ACCESS_KEY'))
                log.info("Using AWS SQS fixed credentials from environment")
            }
        }
        
        if(credentialsProvider == null) {
            throw new IllegalStateException(
            "Unable to resolve credentials for AWS SQS connection. Please specify AWS " +
            "profile in your credentials file, or specify accessKey and accessSecret in your config file")
        }
 
        def clientBuilder = SqsClient.builder().credentialsProvider(credentialsProvider)
        if(config.region)
            clientBuilder.region(Region.of((String)config.region))

        SQSConnectionFactory connectionFactory = new SQSConnectionFactory(
                 new ProviderConfiguration(),
                 clientBuilder.build());

        // Create the connection
        return connectionFactory.createConnection();
    }
}