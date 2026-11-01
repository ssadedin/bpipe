/*
 * in_container runs in a docker container (see bpipe.config), on_host does not.
 * Both read and write files in the run directory.
 */
in_container = {
    transform('.txt') to('.upper.txt') {
        exec """
            echo "CONTAINER RELEASE: \$(cat /etc/alpine-release)"

            echo "CONTAINER UID: \$(id -u)"

            tr a-z A-Z < $input.txt > $output.txt
        """
    }
}

on_host = {
    transform('.upper.txt') to('.host.txt') {
        exec """
            echo "HOST RELEASE: \$(cat /etc/alpine-release 2>/dev/null || echo none)"

            cp $input.txt $output.txt
        """
    }
}

run {
    in_container + on_host
}
