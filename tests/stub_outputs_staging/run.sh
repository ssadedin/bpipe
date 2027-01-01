source ../testsupport.sh

# Stub outputs are used for a command that has a staging area and a container configured, without using either, and the command is shown as it was written
rm -rf .bpipe test.csv
echo "REAL" > test.txt

bpipe run -r test.groovy test.txt > test.out 2>&1 || err "Pipeline failed with stub outputs"

grep -q "Stage hello using stub outputs" test.out || err "Stub outputs were not used"
grep -q "cat test.txt > test.csv" test.out || err "The command was not shown as written"
grep -q "s3://" test.out && err "The command was shown with its staged paths"
grep -q "docker run" test.out && err "The command was shown with its container launcher"
grep -q "STUB" test.csv || err "Output was not copied from its stub file"

true
