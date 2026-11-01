source ../testsupport.sh

requires_docker

rm -rf test.upper.txt .bpipe *.id.txt *.exit.txt

printf "hello\n" > test.txt

run test.txt

exists test.upper.txt

# The command writes the container's alpine release, then the converted input
head -1 test.upper.txt | grep -q '^3\.20' || err "Command did not run in the alpine container: $(cat test.upper.txt)"

[ "$(tail -1 test.upper.txt)" == "HELLO" ] || err "Output has unexpected content: $(cat test.upper.txt)"

# Errors show the command as written, not the container launcher
grep -q "docker run" test.out && err "Error message shows the container launcher instead of the command"

# The job shell runs with errexit, so the container shell must too
grep -q "Command.* in stage fails_early failed" test.out || err "Command with a failing statement did not fail"

grep -q "AFTER FAILURE 42" test.out && err "Command continued after a failing statement"

rm -f *.id.txt *.exit.txt

true
