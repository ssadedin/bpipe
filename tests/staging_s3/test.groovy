/*
 * Inputs of shout are uploaded to S3 and read from there by URL; its output is uploaded
 * from the job and returned by Bpipe (see bpipe.config). count_lines is not staged.
 */
shout = {
    transform('.txt') to('.shout.txt') {
        exec """
            echo "STAGED INPUT: $input.txt"

            INPUT_URL=$input.txt

            echo "STAGED INDEX: \$(aws s3 cp \${INPUT_URL}.idx -)"

            aws s3 cp $input.txt - | tr a-z A-Z > $output.txt
        """
    }
}

count_lines = {
    transform('.shout.txt') to('.count.txt') {
        exec """
            echo "UNSTAGED INPUT: $input.txt"

            wc -l < $input.txt > $output.txt
        """
    }
}

run {
    shout + count_lines
}
