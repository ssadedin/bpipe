source ../testsupport.sh

requires_docker

SCRATCH=$(cd .. && pwd)/docker_staging_scratch

rm -rf $SCRATCH test.sorted.txt .bpipe
mkdir $SCRATCH

printf "c\nb\na\n" > test.txt
echo "index" > test.txt.idx

run test.txt

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

exists test.sorted.txt

[ "$(cat test.sorted.txt | tr '\n' ' ')" == "a b c " ] || err "Sorted output has unexpected content: $(cat test.sorted.txt)"

grep -q "CONTAINER RELEASE: 3.20" test.out || err "Staged command did not run in the alpine container"

grep -q "STAGED INPUT: $SCRATCH/bpipe-.*/test.txt" test.out || err "Staged command did not read input from the scratch area"

grep "STAGED LISTING:" test.out | grep -q "test.txt.idx" || err "Companion index file was not visible in the container"

[ -z "$(ls -A $SCRATCH)" ] || err "Scratch area was not cleaned up: $(ls -A $SCRATCH)"

# Re-running should find everything up to date
run test.txt

grep -q "CONTAINER RELEASE: 3" test.out && err "Staged stage executed again when its outputs were up to date"

rm -rf $SCRATCH

true
