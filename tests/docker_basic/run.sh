source ../testsupport.sh

requires_docker

rm -rf test.upper.txt test.host.txt .bpipe

printf "hello\n" > test.txt

run test.txt

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

exists test.upper.txt test.host.txt

[ "$(cat test.host.txt)" == "HELLO" ] || err "Output has unexpected content: $(cat test.host.txt)"

grep -q "CONTAINER RELEASE: 3.20" test.out || err "Containerised command did not run in the alpine container"

grep -q "CONTAINER UID: $(id -u)$" test.out || err "Containerised command did not run as the current user"

grep -q "HOST RELEASE: none" test.out || err "Host command ran in a container"

# Re-running should find everything up to date
run test.txt

grep -q "CONTAINER RELEASE: 3" test.out && err "Containerised stage executed again when its outputs were up to date"

true
