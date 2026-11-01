/*
 * Containerised commands run through a custom (cluster style) executor, which runs the
 * command script with 'bash -e': the container is launched from that job shell.
 */
in_container = {
    transform('.txt') to('.upper.txt') {
        exec """
            cat /etc/alpine-release > $output.txt

            tr a-z A-Z < $input.txt >> $output.txt
        """
    }
}

fails_early = {
    exec """
        false

        echo "AFTER FAILURE \$((40+2))"
    """
}

run {
    in_container + fails_early
}
