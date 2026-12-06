source ../testsupport.sh

# Secrets configured in the secrets { } section reach the commands that require them via a
# secrets.env file, which is deleted as soon as it is loaded, and the values are never
# recorded anywhere by Bpipe.

SECRET="s3cr3t 'quoted' \$NOT_EXPANDED=x"

printf 'API_TOKEN=%s\nSHARED=from_secret\n' "$SECRET" > secret_values.env
chmod 600 secret_values.env

run

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

# The secret overrides the env setting with the same name; no secrets.env file exists while
# the command runs
expected="$SECRET|from_secret|plain|0"

[ "$(cat local.txt)" == "$expected" ] || err "Local executor: secret not delivered intact: $(cat local.txt)"

[ "$(cat cluster.txt)" == "$expected" ] || err "Custom executor: secret not delivered intact: $(cat cluster.txt)"

[ "$(cat no_secret.txt)" == "unset|from_env" ] || err "Command without secrets should not receive them: $(cat no_secret.txt)"

ls .bpipe/commandtmp/*/secrets.env > /dev/null 2>&1 && err "secrets.env files should be deleted"

[ $(ls .bpipe/commandtmp/*/job.env | wc -l) -eq 3 ] || err "job.env files should remain as a record"

# The value must not be recorded anywhere Bpipe writes
grep -rqF "s3cr3t" commandlog.txt test.out .bpipe doc && err "Secret value found in Bpipe output: $(grep -rlF s3cr3t commandlog.txt test.out .bpipe doc)"

# Test mode lists the secrets without issuing them
rm -rf .bpipe
mv secret_values.env secret_values.env.away

bpipe test test.groovy > test.out 2>&1

mv secret_values.env.away secret_values.env

grep -q "with secrets: api" test.out || err "Test mode should list the secrets the command would receive"

# A reference to an undefined secret is reported before anything runs
rm -rf .bpipe local.txt

bpipe run --env bad_reference test.groovy > test.out 2>&1

grep -q "requires secret 'no_such_secret'" test.out || err "Expected undefined secret to be reported"

[ -e local.txt ] && err "No command should run when a secret reference is invalid"

# A secret that cannot be issued fails the command that requires it
rm -rf .bpipe local.txt
rm secret_values.env

bpipe run test.groovy > test.out 2>&1

grep -q "secret_values.env for secret api does not exist" test.out || err "Expected missing secret file to be reported"

[ -e local.txt ] && err "Command should not run when its secret cannot be issued"

true
