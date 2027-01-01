# Staging Files for Commands

## Introduction

By default, commands read and write files in place, in the directory where your pipeline runs. 
Sometimes it is better for a command to work on files somewhere else:

- On an HPC cluster, I/O heavy commands such as sorting or alignment can be much faster, and put 
  less load on shared storage, if they use fast disk local to the compute node.
- Commands running on cloud instances may not have access to your files at all, and many 
  tools can read directly from S3.

Bpipe can do this for you by *staging* the files: it copies a command's inputs to a staging area, 
changes the command to use the staged files, and returns the outputs to their normal location when the 
command succeeds. Your pipeline script does not need to change, and other stages do not need to know 
that staging was used.

To replace commands with output files that you provide, for testing, see [Stub Outputs](StubOutputs.md).

## Using Scratch Storage on the Compute Node

Define a staging area in the `stagingAreas` section of your `bpipe.config` file, then refer to it by 
name with the `staging` attribute of the commands that should use it:

```groovy
stagingAreas {
    scratch {
        type = 'directory'
        path = '/scratch'
    }
}

commands {
    sort_bam {
        staging = 'scratch'
    }
}
```

Then in your Bpipe script:

```groovy
sort_bam = {
    filter("sorted") {
        exec "samtools sort -o $output.bam $input.bam", "sort_bam"
    }
}
```

The command that runs uses paths such as `/scratch/bpipe-alice-1234-7/home/alice/project/sample.bam`. 
Each command has its own directory, which is removed when the command ends, whether or not it
succeeds.

Like other command settings, `staging` can also be set for a stage in the `stages` section, or
for all commands by placing it at the top level of the configuration. In that case, you can 
turn it off for specific commands:

```groovy
staging = 'scratch'

commands {
    small_job {
        staging = false
    }
}
```

The `path` must be the same on every compute node, and must have enough space for the inputs and outputs of 
the commands that run there.

## Which Files are Staged

- **Inputs** are staged if Bpipe knows that they are inputs to the command and their full path appears 
  in it, for example through `$input.bam`.
- **Companion files** of those inputs, such as indexes, are staged with them if they exist. For
  `sample.bam` this includes `sample.bam.bai` and `sample.bai`, and for `ref.fa` it
  includes `ref.fa.fai` and `ref.dict`.
- **Outputs** that Bpipe knows about are written to the staging area and returned.

Everything else is used from its normal location. In particular, the command is not changed for:

- directories
- files that the command refers to without using `$input`, such as a hard coded path to reference data
- paths derived from an input or output, such as `$input.prefix` or `${input.bam}.bai`
- files that the command writes without declaring them as outputs

The extensions recognised as companion files are `.bai`, `.crai`, `.csi`, `.tbi`, `.fai`, `.dict`,
`.gzi` and `.idx`. To use different ones, set `companions` in the staging area:

```groovy
stagingAreas {
    scratch {
        type = 'directory'
        path = '/scratch'
        companions = ['.bai', '.fai', '.dict', '.pac', '.bwt']
    }
}
```

## When Commands Fail

If a command fails, its exit code is reported as usual, and its staged outputs are discarded, so incomplete 
files are never copied back. If Bpipe cannot copy a file to or from the staging area, the command fails with
a message that starts with `Bpipe staging`.

Error messages, `bpipe test` and the command log show the command with its original paths. The command 
that was actually executed can be found in the Bpipe log file.

## Using Staging with Containers

Staging works with commands that run in [containers](Containers.md). Files are copied outside the 
container, and the staging directory is made available inside it automatically, so you do not need to
configure it as storage for the container.

## Staging in S3

A staging area with type `s3` places inputs in an S3 bucket, and the command reads them using `s3://` URLs:

```groovy
stagingAreas {
    s3 {
        type = 's3'
        bucket = 'my-scratch-bucket'
    }
}

commands {
    flagstat {
        staging = 's3'
    }
}
```

Then in your Bpipe script:

```groovy
flagstat = {
    transform("txt") {
        exec "samtools flagstat $input.bam > $output.txt", "flagstat"
    }
}
```

With this configuration, the command runs as:

```
samtools flagstat s3://my-scratch-bucket/bpipe/home/alice/project/sample.bam > /tmp/bpipe-alice-1234-7/home/alice/project/sample.txt
```

This is only useful for tools that can read `s3://` URLs directly. Many bioinformatics tools can, depending 
on how they were built. For others, the command can use `aws s3 cp $input.bam -` to stream the file.

The files are transferred as follows:

1. Before the command starts, Bpipe uploads the inputs, so that compute resources are not held during the upload.
2. The command reads inputs from S3, and writes outputs to a local directory on the machine where it runs.
3. If the command succeeds, its outputs are uploaded to the bucket using the `aws` command line tool.
4. After the command's resources are released, Bpipe downloads the outputs to their normal location.

### Options

| Option | Default | Description |
|---|---|---|
| `bucket` | (required) | Name of the bucket |
| `prefix` | `bpipe` | Prefix for the keys of staged files |
| `region` | top level `region` setting, then `AWS_REGION`, `AWS_DEFAULT_REGION`, then `us-east-1` | Region of the bucket |
| `path` | `/tmp` | Directory for outputs, on the machine where the command runs |
| `cleanup` | `true` | Whether to delete staged files when the pipeline succeeds |
| `profile` | none | Credentials profile that Bpipe uses for its own transfers |
| `endpoint` | none | URL of an S3 compatible store, such as MinIO |
| `companions` | see above | Extensions of companion files to stage |

### Requirements

The machine where the command runs needs the `aws` command line tool. Bpipe checks for it before running 
a command that has outputs.

### Credentials

Credentials are needed in two places:

- **Bpipe** uses the `profile` of the staging area if there is one, otherwise the top level `accessKey` and 
  `accessSecret` settings (which may be URLs, see [AWS](AWS.md)), otherwise the standard AWS sources (environment variables, your default 
  profile, or the role of the instance Bpipe runs on). Note that a `profile` configured for the AWSEC2 
  executor is not used: set it in the staging area as well.
- **Commands**, and the `aws` tool that uploads their outputs, use the credentials of the 
  machine where they run. On EC2 this is normally an instance profile, and on a cluster it is usually your
  own AWS configuration. 

Bpipe never writes its credentials into the commands it runs. It does set the region (and the endpoint, if there is
one) in the environment of the command, including inside containers.

A container does not have access to the AWS configuration of your account on the host. If a command running in a 
container outside EC2 needs to read from S3, pass the credentials through the container options. For 
example, to pass on environment variables that are set where the job runs:

```groovy
commands {
    flagstat {
        staging = 's3'
        container {
            type = 'docker'
            image = 'my-samtools-image'
            options = ['--rm', '-e', 'AWS_ACCESS_KEY_ID', '-e', 'AWS_SECRET_ACCESS_KEY']
        }
    }
}
```

Both sets of credentials need permission to read and write objects in the bucket. Bpipe's own also need 
permission to delete objects, and to list the bucket (without it, S3 reports a missing object as an access error).

### Reuse and Cleanup

Files are uploaded once: if several commands use the same input, or the file is unchanged since an 
earlier run, the existing copy in the bucket is used. 

When the pipeline succeeds, Bpipe deletes the files it staged. If it fails they are kept, so 
that they do not need to be uploaded again when you retry. Set `cleanup = false` to keep them in both cases.

Files from runs that failed and were never retried stay in the bucket, so it is a good idea to add a lifecycle 
rule to the bucket that expires objects under the prefix after a few days.

## Staging in S3 for EC2 Instances

Staging in S3 is a convenient way to run only some commands of a pipeline on 
[EC2 instances](AWS.md), because the instances do not need access to your files, and can be terminated
without waiting for outputs to be copied back to you:

```groovy
accessKey = '<your access key>'
accessSecret = '<your secret access key>'
region = 'ap-southeast-2'

stagingAreas {
    s3 {
        type = 's3'
        bucket = 'my-scratch-bucket'
    }
}

commands {
    flagstat {
        executor = 'AWSEC2'
        keypair = '<path to pem file>'
        securityGroup = '<security group to use>'
        image = '<ami to use>'
        user = 'ec2-user'
        instanceType = 'm5.large'
        instanceProfile = '<profile that can access the bucket>'
        staging = 's3'
    }
}
```

Some things to note:

- `instanceProfile` is required, unless you use an existing instance with `instanceId`. The role 
  it refers to must be able to read and write the bucket.
- The image must include the `aws` command line tool.
- The `transfer` option is ignored for commands staged in S3, so you can still set it for
  other commands.
- If the command runs in a container, Bpipe launches the instance with a metadata hop limit of 2, so that 
  tools in the container can get the credentials of the instance profile. Set `metadataHopLimit` to use a different value.
- Bpipe prints a warning if the bucket is in a different region to the instance, because transfers are then 
  slower and may be charged for. To check this it needs the `s3:GetBucketLocation` permission.

## Limitations

- If a command staged in S3 finishes while Bpipe is not running, its outputs are not downloaded when the 
  pipeline is resumed, and the command has to run again.
- Input directories are not staged. A command on an EC2 instance that needs one must get it another way.
- Only files on local (or shared) storage are staged. Files in other configured file systems are used as they are.
