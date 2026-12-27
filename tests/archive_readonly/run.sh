source ../testsupport.sh

echo "test data" > test.txt

bpipe run test.groovy test.txt > test.out 2>&1
grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"
exists .bpipe commandlog.txt test.txt.hello

# Record the original archived state so we can verify exact restoration
find .bpipe -type f -printf '%P\t%s\t%T@\n' | sort > before.timestamps
sha256sum $(find .bpipe -type f | sort) > before.hashes
cp commandlog.txt before.commandlog

bpipe archive > archive.out 2>&1 || err "bpipe archive failed"
exists .bpipe.zip
notexists .bpipe commandlog.txt
grep -q "Archived" archive.out || err "Archive did not report archived files"

# The archive should be a polyglot: SQLite database prefix followed by zip
head -c 15 .bpipe.zip | grep -q "SQLite format 3" || err "Archive does not start with the SQLite database prefix"
ARCHIVE_SHA=$(sha256sum .bpipe.zip | cut -d' ' -f1)

# Read-only commands must work from the archive without restoring .bpipe
bpipe history > history.out 2>&1 || err "bpipe history failed while archived"
grep -q "test.groovy" history.out || err "History did not contain the pipeline run"

bpipe query test.txt.hello > query.out 2>&1 || err "bpipe query failed while archived"
grep -q "test.txt.hello" query.out || err "Query did not show the output"

bpipe log -n 100 > log.out 2>&1 || err "bpipe log failed while archived"
grep -q "Pipeline Succeeded" log.out || err "Log did not show pipeline output"

bpipe checks > checks.out 2>&1 || err "bpipe checks failed while archived"
grep -q "Passed" checks.out || err "Checks did not show passed check"

bpipe stats > stats.out 2>&1 || err "bpipe stats failed while archived"
grep -q "Pipeline Succeeded" stats.out || err "Stats did not show pipeline result"

bpipe status > status.out 2>&1 || err "bpipe status failed while archived"
grep -q "Pipeline Succeeded" status.out || err "Status did not show pipeline result"

notexists .bpipe commandlog.txt
[ "$(sha256sum .bpipe.zip | cut -d' ' -f1)" = "$ARCHIVE_SHA" ] || err "Read-only commands modified the archive file"

# Modifying commands must be refused with the archived message
bpipe run test.groovy test.txt > blocked.out 2>&1
[ $? -ne 0 ] || err "bpipe run should fail while archived"
grep -q "This bpipe analysis is archived: run 'bpipe unarchive' to restore the files first" blocked.out || err "Archived message not shown for run"

bpipe cleanup -y > blocked_cleanup.out 2>&1
[ $? -ne 0 ] || err "bpipe cleanup should fail while archived"
grep -q "This bpipe analysis is archived: run 'bpipe unarchive' to restore the files first" blocked_cleanup.out || err "Archived message not shown for cleanup"

bpipe checks -o hello > blocked_checks.out 2>&1
[ $? -ne 0 ] || err "bpipe checks -o should fail while archived"
grep -q "This bpipe analysis is archived: run 'bpipe unarchive' to restore the files first" blocked_checks.out || err "Archived message not shown for check override"

notexists .bpipe commandlog.txt

# Unarchive restores everything exactly
bpipe unarchive > unarchive.out 2>&1 || err "bpipe unarchive failed"
exists .bpipe commandlog.txt
notexists .bpipe.zip
cmp commandlog.txt before.commandlog || err "commandlog.txt was not restored exactly"

find .bpipe -type f -printf '%P\t%s\t%T@\n' | sort > after.timestamps
sha256sum $(find .bpipe -type f | sort) > after.hashes
diff -u before.timestamps after.timestamps || err ".bpipe file timestamps were not restored exactly"
diff -u before.hashes after.hashes || err ".bpipe file contents were not restored exactly"

# Functional commands work again after unarchive
bpipe run test.groovy test.txt > rerun.out 2>&1 || err "Pipeline run failed after unarchive"
grep -q "Pipeline Succeeded" rerun.out || err "Pipeline did not succeed after unarchive"

true
