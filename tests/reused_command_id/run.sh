source ../testsupport.sh

# If a command id is allocated again (here because the saved id is lost), files left by the
# earlier command must not affect the new one. Its output has the same length as the old
# output, which used to cause it not to be shown at all.
rm -rf .bpipe

export RUN_NAME=one
run

grep -q 'Processing one' test.out || err 'Output of first run was not shown'

rm .bpipe/commandid

export RUN_NAME=two
bpipe run test.groovy > test.out 2>&1

[ $(ls .bpipe/commandtmp | wc -l) -eq 1 ] || err "Command id was not reused, so this test has no effect"

grep -q 'Processing two' test.out || err 'Output was not shown for a command with a reused id'

true
