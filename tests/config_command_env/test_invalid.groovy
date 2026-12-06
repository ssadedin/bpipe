invalid_stage = {
    exec 'echo "$MULTI_LINE" > invalid.txt', "invalid_env"
}

run { invalid_stage }
