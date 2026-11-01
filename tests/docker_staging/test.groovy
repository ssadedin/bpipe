/*
 * sort_lines is staged to a scratch directory and runs in a docker container (see
 * bpipe.config): staging happens outside the container and the stage directory is
 * mounted into it.
 */
sort_lines = {
    transform('.txt') to('.sorted.txt') {
        exec """
            echo "CONTAINER RELEASE: \$(cat /etc/alpine-release)"

            echo "STAGED INPUT: $input.txt"

            echo "STAGED LISTING: \$(ls \$(dirname $input.txt) | tr '\\n' ' ')"

            sort $input.txt > $output.txt
        """
    }
}

run {
    sort_lines
}
