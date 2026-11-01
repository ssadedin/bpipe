/*
 * A failing statement in a containerised command must fail the command (commands run
 * with errexit), even though later statements would succeed.
 */
fails_early = {
    transform('.txt') to('.out.txt') {
        exec """
            false

            echo "AFTER FAILURE \$((40+2))"

            cp $input.txt $output.txt
        """, "in_container"
    }
}

run {
    fails_early
}
