source ../testsupport.sh

echo "test data" > test.txt

bpipe run test.groovy test.txt > test.out 2>&1
grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"
exists .bpipe commandlog.txt test.txt.hello

# Add a large log (> 2MB, > 5000 lines) to exercise cached tails
LOG_ID=999999
python3 - "$LOG_ID" <<'PY'
import sys
path = f'.bpipe/logs/{sys.argv[1]}.log'
with open(path, 'w') as f:
    for i in range(6000):
        f.write(f"tail-test-line-{i:05d} " + ("x" * 400) + "\n")
PY

# Record the original archived state so we can verify exact restoration.
#
# Timestamps are compared to microsecond precision: the archive stores full
# nanoseconds, but on JDK < 15 Files.setLastModifiedTime is implemented with
# utimes(2) on Linux, which truncates to microseconds (JDK-8181493). CI runs on
# JDK 11, so demanding nanosecond equality fails there even though restoration
# is otherwise exact. Truncate textually (not via float maths) to avoid rounding.
record_timestamps() {
    find .bpipe -type f -printf '%P\t%s\t%T@\n' | sort | \
        awk -F'\t' 'BEGIN{OFS="\t"} { split($3, t, "."); $3 = t[1] "." substr(t[2] "000000", 1, 6); print }'
}
record_timestamps > before.timestamps
sha256sum $(find .bpipe -type f | sort) > before.hashes
cp commandlog.txt before.commandlog

bpipe archive > archive.out 2>&1 || err "bpipe archive failed"
exists .bpipe.zip
notexists .bpipe commandlog.txt
grep -q "Archived" archive.out || err "Archive did not report archived files"

# The large log should have a cached tail entry in the archive
python3 - "$LOG_ID" <<'PY'
import sys, zipfile
tail_name = f'.bpipe_tails/.bpipe/logs/{sys.argv[1]}.log'
z = zipfile.ZipFile('.bpipe.zip')
assert tail_name in z.namelist(), f"missing cached tail {tail_name}"
lines = z.read(tail_name).decode().splitlines()
assert len(lines) == 5000, f"expected 5000 cached tail lines, got {len(lines)}"
assert lines[0].startswith('tail-test-line-01000'), lines[0][:40]
assert lines[-1].startswith('tail-test-line-05999'), lines[-1][:40]
PY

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

# A short tail should come from the cached tail; a request beyond 5000 lines
# should fall back to reading the complete log.
bpipe log -n 5 $LOG_ID > log_tail.out 2>&1 || err "bpipe log -n 5 failed while archived"
grep -q "tail-test-line-05999" log_tail.out || err "Short log tail did not include the last line"

bpipe log -n 5500 $LOG_ID > log_long_tail.out 2>&1 || err "bpipe log -n 5500 failed while archived"
grep -q "tail-test-line-00600" log_long_tail.out || err "Long log tail did not read beyond the cached 5000 lines"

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
notexists .bpipe.zip .bpipe_tails
cmp commandlog.txt before.commandlog || err "commandlog.txt was not restored exactly"

record_timestamps > after.timestamps
sha256sum $(find .bpipe -type f | sort) > after.hashes
diff -u before.timestamps after.timestamps || err ".bpipe file timestamps were not restored exactly"
diff -u before.hashes after.hashes || err ".bpipe file contents were not restored exactly"

# Functional commands work again after unarchive
bpipe run test.groovy test.txt > rerun.out 2>&1 || err "Pipeline run failed after unarchive"
grep -q "Pipeline Succeeded" rerun.out || err "Pipeline did not succeed after unarchive"

# Re-archiving when an older archive already exists must rebuild atomically and
# replace it with the new state.
bpipe archive > rearchive1.out 2>&1 || err "Archive before re-archive setup failed"
cp .bpipe.zip old_archive.zip
bpipe unarchive > rearchive_unarchive.out 2>&1 || err "Unarchive before re-archive failed"
mv old_archive.zip .bpipe.zip

# Modify the working analysis so the new archive differs from the old one
rm -f test.txt.hello
bpipe run test.groovy test.txt > rerun2.out 2>&1 || err "Pipeline run before re-archive failed"
grep -q "Pipeline Succeeded" rerun2.out || err "Pipeline did not succeed before re-archive"

bpipe archive > rearchive2.out 2>&1 || err "Re-archiving with an existing archive failed"
grep -q "Re-archived" rearchive2.out || err "Re-archive did not report replacing the archive"
notexists .bpipe commandlog.txt
exists .bpipe.zip

bpipe history > rearchive_history.out 2>&1 || err "History failed after re-archive"
[ "$(grep -c 'test.groovy' rearchive_history.out)" -ge 3 ] || err "Re-archived history is missing newer run entries"

# Re-archiving an already archived analysis is a safe no-op
NEW_SHA=$(sha256sum .bpipe.zip | cut -d' ' -f1)
bpipe archive > already_archived.out 2>&1 || err "Archiving an already archived analysis should be a no-op"
grep -q "already archived" already_archived.out || err "Expected already archived message"
[ "$(sha256sum .bpipe.zip | cut -d' ' -f1)" = "$NEW_SHA" ] || err "No-op re-archive changed the archive"

bpipe unarchive > rearchive_unarchive2.out 2>&1 || err "Unarchive after re-archive failed"
bpipe query test.txt.hello > rearchive_query.out 2>&1 || err "Query failed after re-archive"
grep -q "test.txt.hello" rearchive_query.out || err "Query did not show output after re-archive"

true
