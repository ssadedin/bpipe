source ../testsupport.sh

# Stages through a local S3 compatible server, with the aws tool run from a container
requires_docker

S3MOCK_IMAGE=adobe/s3mock:3.12.0
AWS_IMAGE=amazon/aws-cli:2.27.0
for image in $S3MOCK_IMAGE $AWS_IMAGE;
do
    if ! docker image inspect $image > /dev/null 2>&1 && ! docker pull $image > /dev/null 2>&1;
    then
        echo "SKIPPED: docker image $image is not available"
        exit 0
    fi
done

rm -rf scratch test.shout.txt test.count.txt .bpipe
mkdir scratch

export STAGING_S3_TEST_DIR="$PWD"
export STAGING_S3_SCRATCH="$PWD/scratch"
export S3MOCK_PORT=$((20000 + RANDOM % 10000))
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
export PATH="$PWD/bin:$PATH"

S3MOCK=bpipe-staging-s3-$$
docker run -d --rm --name $S3MOCK -p 127.0.0.1:$S3MOCK_PORT:9090 -e initialBuckets=bpipe-test $S3MOCK_IMAGE > /dev/null || err "Failed to start the S3 server"
trap "docker rm -f $S3MOCK > /dev/null 2>&1" EXIT

for i in $(seq 1 60);
do
    curl -s -o /dev/null http://localhost:$S3MOCK_PORT/bpipe-test && break
    sleep 1
done

function bucket_keys() {
    curl -s "http://localhost:$S3MOCK_PORT/bpipe-test?list-type=2" | grep -o '<Key>[^<]*</Key>'
}

printf "c\nb\na\n" > test.txt
echo "index" > test.txt.idx

run test.txt

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

exists test.shout.txt test.count.txt

[ "$(cat test.shout.txt | tr '\n' ' ')" == "C B A " ] || err "Staged output has unexpected content: $(cat test.shout.txt)"

[ "$(cat test.count.txt)" == "3" ] || err "Count output has unexpected content: $(cat test.count.txt)"

grep -q "STAGED INPUT: s3://bpipe-test/bpipe$PWD/test.txt" test.out || err "Staged command did not read its input from S3"

grep -q "STAGED INDEX: index" test.out || err "Companion index file was not uploaded next to the input"

grep "UNSTAGED INPUT:" test.out | grep -q "s3://" && err "Unstaged command should not read from S3"

[ -z "$(ls -A scratch)" ] || err "Output staging directory was not cleaned up: $(ls -A scratch)"

[ -z "$(bucket_keys)" ] || err "Staged objects were not deleted after the pipeline succeeded: $(bucket_keys)"

# Re-running should find everything up to date
run test.txt

grep -q "STAGED INPUT" test.out && err "Staged stage executed again when its outputs were up to date"
grep -q "UNSTAGED INPUT" test.out && err "Unstaged stage executed again when its outputs were up to date"

true
