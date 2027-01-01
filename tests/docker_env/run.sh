source ../testsupport.sh

# The env settings and secrets of a command that runs in a container reach the command, and
# secret values are not recorded anywhere by Bpipe
requires_docker

rm -rf local.txt cluster.txt .bpipe commandlog.txt

SECRET="s3cr3t 'quoted' \$NOT_EXPANDED=x"

printf 'API_TOKEN=%s\nSHARED=from_secret\n' "$SECRET" > secret_values.env
chmod 600 secret_values.env

run

grep -q "Pipeline Succeeded" test.out || err "Pipeline did not succeed"

expected="3.20|$SECRET|from_secret|it's plain|/container_home"

[ "$(cat local.txt)" == "$expected" ] || err "Local executor: environment not delivered to the container: $(cat local.txt)"

[ "$(cat cluster.txt)" == "$expected" ] || err "Custom executor: environment not delivered to the container: $(cat cluster.txt)"

ls .bpipe/commandtmp/*/secrets.env > /dev/null 2>&1 && err "secrets.env files should be deleted"

grep -rqF "s3cr3t" commandlog.txt test.out .bpipe doc && err "Secret value found in Bpipe output: $(grep -rlF s3cr3t commandlog.txt test.out .bpipe doc)"

true
