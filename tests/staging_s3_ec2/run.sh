source ../testsupport.sh

# Runs commands staged in S3 with the AWS EC2 executor, without AWS: LocalStack emulates S3 and
# the EC2 API, and a container running sshd stands in for the instances it "launches"
requires_docker

LOCALSTACK_IMAGE=localstack/localstack:3.8.1
AWS_IMAGE=amazon/aws-cli:2.27.0
INSTANCE_IMAGE=bpipe-test-ec2-instance

# Not pulled here because localstack is too large to fetch within the time limit of a test
for image in $LOCALSTACK_IMAGE $AWS_IMAGE;
do
    if ! docker image inspect $image > /dev/null 2>&1;
    then
        echo "SKIPPED: docker image $image is not available: please run docker pull $image"
        exit 0
    fi
done

for tool in ssh scp rsync ssh-keygen;
do
    command -v $tool > /dev/null || { echo "SKIPPED: $tool is not available"; exit 0; }
done

export REAL_SSH=$(command -v ssh) REAL_SCP=$(command -v scp)

LOCALSTACK=bpipe-ec2-localstack-$$
INSTANCE=bpipe-ec2-instance-$$
trap "docker rm -f $LOCALSTACK $INSTANCE > /dev/null 2>&1" EXIT

rm -rf work test.*.txt .bpipe
mkdir -p work/instance_tmp
chmod 777 work/instance_tmp

export STAGING_EC2_TEST_DIR="$PWD"
export LOCALSTACK_PORT=$((20000 + RANDOM % 5000))
SSH_PORT=$((25000 + RANDOM % 5000))

docker run -d --rm --name $LOCALSTACK -p 127.0.0.1:$LOCALSTACK_PORT:4566 -e SERVICES=s3,ec2,iam $LOCALSTACK_IMAGE > /dev/null || err "Failed to start LocalStack"

docker build -q -t $INSTANCE_IMAGE instance > work/build.out 2>&1 || { echo "SKIPPED: unable to build the instance image: $(tail -3 work/build.out)"; exit 0; }

ssh-keygen -q -t ed25519 -N '' -f work/key.pem

# The stage directory has the same path on the host, so that docker (the host's) can mount it
docker run -d --rm --name $INSTANCE --network host \
    -e SSH_PORT=$SSH_PORT -e AUTHORIZED_KEY="$(cat work/key.pem.pub)" \
    -v /var/run/docker.sock:/var/run/docker.sock \
    -v "$PWD/work/instance_tmp:$PWD/work/instance_tmp" \
    $INSTANCE_IMAGE > /dev/null || err "Failed to start the instance"

cat > work/ssh_config <<END
Host *.amazonaws.com
    HostName 127.0.0.1
    Port $SSH_PORT
    UserKnownHostsFile $PWD/work/known_hosts
    LogLevel ERROR
END

function aws() {
    docker run --rm --network host -e AWS_ACCESS_KEY_ID=test -e AWS_SECRET_ACCESS_KEY=test \
        -e AWS_DEFAULT_REGION=ap-southeast-2 $AWS_IMAGE --endpoint-url http://localhost:$LOCALSTACK_PORT "$@"
}

for i in $(seq 1 60);
do
    curl -sf -o /dev/null http://localhost:$LOCALSTACK_PORT/_localstack/health && break
    sleep 1
done
aws s3 mb s3://bpipe-test > /dev/null || err "Failed to create the bucket"
aws iam create-instance-profile --instance-profile-name bpipe-test > /dev/null || err "Failed to create the instance profile"

export PATH="$PWD/bin:$PATH"

function instance_states() {
    aws ec2 describe-instances --query 'Reservations[].Instances[].State.Name' --output text | tr '\t' '\n' | sort | uniq -c | xargs
}

printf "c\nb\na\n" > test.txt

run test.txt

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

[ "$(cat test.shout.txt | xargs)" == "C B A" ] || err "Output has unexpected content: $(cat test.shout.txt)"
[ "$(cat test.reverse.txt | xargs)" == "A B C" ] || err "Output of the container has unexpected content: $(cat test.reverse.txt)"
[ "$(cat test.count.txt | xargs)" == "3" ] || err "Count has unexpected content"

grep -q "SHOUT INPUT: s3://bpipe-test/bpipe$PWD/test.txt" test.out || err "Command on the instance did not read its input from S3"
grep -q "REVERSE INPUT: s3://bpipe-test/bpipe$PWD/test.shout.txt" test.out || err "Command in a container on the instance did not read its input from S3"

grep -q "TRANSFER" test.out && err "Files of a staged command were also transferred directly"

[ "$(instance_states)" == "2 terminated" ] || err "Expected 2 terminated instances but found: $(instance_states)"

[ -z "$(aws s3 ls --recursive s3://bpipe-test)" ] || err "Staged objects were not deleted after the pipeline succeeded"

[ -z "$(ls -A work/instance_tmp)" ] || err "Stage directory was not removed from the instance"

# A failing command: its exit status is reported, and its output is not returned
export STAGING_EC2_FAIL=true
run test.txt

grep -q "Pipeline Failed" test.out || err "Pipeline should have failed"
grep -q "status = 7" test.out || err "Exit status of the command was not reported"
notexists test.broken.txt
[ "$(instance_states)" == "3 terminated" ] || err "Expected 3 terminated instances but found: $(instance_states)"
[ -z "$(ls -A work/instance_tmp)" ] || err "Stage directory was not removed from the instance after a failure"

rm -rf work

true
