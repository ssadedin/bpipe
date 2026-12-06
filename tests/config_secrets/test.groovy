// Single-quoted Groovy strings, so that the shell (not Groovy) expands the variables.
// Each command also counts the secrets.env files present while it runs: the loader deletes
// the file before the command starts.
local_stage = {
    exec 'printf "%s|%s|%s|%s" "$API_TOKEN" "$SHARED" "$PLAIN" "$(ls .bpipe/commandtmp/*/secrets.env 2>/dev/null | wc -l | tr -d " ")" > local.txt'
}

cluster_stage = {
    exec 'printf "%s|%s|%s|%s" "$API_TOKEN" "$SHARED" "$PLAIN" "$(ls .bpipe/commandtmp/*/secrets.env 2>/dev/null | wc -l | tr -d " ")" > cluster.txt', "fake_cluster"
}

no_secret_stage = {
    exec 'printf "%s|%s" "${API_TOKEN-unset}" "$SHARED" > no_secret.txt'
}

run { local_stage + cluster_stage + no_secret_stage }
