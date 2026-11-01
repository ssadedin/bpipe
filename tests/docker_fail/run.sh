source ../testsupport.sh

requires_docker

rm -rf test.out.txt .bpipe

printf "hello\n" > test.txt

run test.txt

grep -q "Pipeline Failed" test.out || err "Pipeline did not fail"

grep -q "AFTER FAILURE 42" test.out && err "Command continued after a failing statement"

notexists test.out.txt

true
