// Single-quoted Groovy strings, so that the shell (not Groovy) expands the variables
local_stage = {
    exec 'printf "%s|%s|%s|%s" "$SPACES" "$SINGLE" "$DOLLAR" "$EQUALS" > local.txt'
}

cluster_stage = {
    exec 'printf "%s|%s|%s|%s" "$SPACES" "$SINGLE" "$DOLLAR" "$EQUALS" > cluster.txt', "fake_cluster"
}

run { local_stage + cluster_stage }
