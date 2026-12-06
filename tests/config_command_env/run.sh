source ../testsupport.sh

# Environment configured with env { } must reach commands via a job.env file loaded by the
# generated command script, without being added to the command text itself.

run

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

expected="hello world|it's quoted|\$HOME stays literal|a=b=c"

[ "$(cat local.txt)" == "$expected" ] || err "Local executor: environment values not delivered intact: $(cat local.txt)"

[ "$(cat cluster.txt)" == "$expected" ] || err "Custom executor: environment values not delivered intact: $(cat cluster.txt)"

[ $(grep -l "^SPACES=hello world$" .bpipe/commandtmp/*/job.env | wc -l) -eq 2 ] || err "Expected a job.env file for each command"

grep -q "export" commandlog.txt && err "commandlog.txt should not contain exports of environment variables"

grep -q "hello world" commandlog.txt && err "commandlog.txt should not contain environment values"

grep -q "export SPACES" test.out && err "Pipeline output should not show exports of environment variables"

# Test mode no longer shows the environment in the command, so it should list the variables
rm -rf .bpipe

bpipe test test.groovy > test.out 2>&1

grep -q "with environment variables: SPACES, SINGLE, DOLLAR, EQUALS" test.out || err "Test mode should list the environment variables the command would receive"

# Values that cannot be represented are rejected with a clear error
rm -rf .bpipe

bpipe run test_invalid.groovy > test.out 2>&1

grep -q "contains a line break" test.out || err "Expected multi-line env value to be rejected"

[ -e invalid.txt ] && err "Command with invalid environment should not have run"

true
