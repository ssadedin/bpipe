source ../testsupport.sh

# Make both outputs first: outputs that exist when the pipeline starts and have the
# same inputs share one entry in the output graph
bpipe run make.groovy test.txt > make.out 2>&1

exists out.bam out.bai

run test.txt

# Only the file that was asked for should be gone
exists out.bam
notexists out.bai

grep -q "files were cleaned: out.bai" test.out || err "Failed to find message for cleanup of second output"

true
