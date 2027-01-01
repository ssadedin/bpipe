source ../testsupport.sh

# 1. make_bam's declared outputs are stubbed, along with index files for them that are
#    not declared outputs: test.bam.bai (default bam => bai) and test.didx (dat => didx
#    from bpipe.config, using the "replace extension" naming form)
bpipe run -r --stubs stubs test.groovy test.txt > test.out 2>&1 || err "Pipeline failed with stub outputs"

[ -e doc/index.html ] || err "No HTML report was generated for test"

grep -q "Stage make_bam using stub outputs" test.out || err "Failed to find stub message for stage make_bam"
grep -q "also copying stub index files: test.bam.bai, test.didx" test.out || err "Failed to find message listing stub index files"

grep -q "STUB bam" test.bam || err "test.bam was not copied from its stub file"
grep -q "STUB bai" test.bam.bai || err "Default index test.bam.bai was not copied from its stub file"
grep -q "STUB didx" test.didx || err "Configured index test.didx was not copied from its stub file"
notexists test.bam.flagstat

grep -q "STUB bai" result.txt || err "Downstream stage did not see the stub index"
grep -q "REAL" result.txt && err "Downstream stage saw real outputs, but make_bam should have been stubbed"

# The index must not be older than the file it indexes
[ test.bam -nt test.bam.bai ] && err "Index file is older than the file it indexes"

# 2. Test mode reports the index files that would be copied, without copying anything
rm -rf .bpipe test.bam test.bam.bai test.dat test.didx result.txt
bpipe test --stubs stubs test.groovy test.txt > test.out2 2>&1
grep -q "with index files: test.bam.bai, test.didx" test.out2 || err "Test mode did not report stub index files"
notexists test.bam.bai

# 3. Stub directories can be set in the same section of bpipe.config as the index types
rm -rf .bpipe test.bam test.bam.bai test.dat test.didx result.txt
bpipe run --env dirs_in_config test.groovy test.txt > test.out3 2>&1 || err "Pipeline failed with stub directory from config"
grep -q "Stage make_bam using stub outputs" test.out3 || err "Stub directory in bpipe.config was not used"
grep -q "STUB didx" test.didx || err "Configured index types were not used with a stub directory from config"

true
