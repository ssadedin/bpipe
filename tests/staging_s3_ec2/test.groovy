/*
 * shout and reverse run on (emulated) EC2 instances that share no files with Bpipe: inputs are
 * read from S3 and outputs returned through it. count_lines runs locally.
 */
shout = {
    transform('.txt') to('.shout.txt') {
        exec """
            ls /etc/bpipe-test-instance && echo "SHOUT INPUT: $input.txt"

            [ ! -e $input.txt ] && aws s3 cp $input.txt - | tr a-z A-Z > $output.txt
        """, "shout"
    }
}

reverse = {
    transform('.shout.txt') to('.reverse.txt') {
        exec """
            [ ! -e /etc/bpipe-test-instance ] && echo "REVERSE INPUT: $input.txt"

            aws s3 cp $input.txt - | sort > $output.txt
        """, "reverse"
    }
}

count_lines = {
    transform('.reverse.txt') to('.count.txt') {
        exec """
            wc -l < $input.txt > $output.txt
        """
    }
}

broken = {
    transform('.txt') to('.broken.txt') {
        exec """
            echo "partial" > $output.txt

            exit 7
        """, "broken"
    }
}

run {
    System.getenv('STAGING_EC2_FAIL') ? broken : shout + reverse + count_lines
}
