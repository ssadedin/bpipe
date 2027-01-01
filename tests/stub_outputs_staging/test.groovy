hello = {
    transform('.txt') to('.csv') {
        exec """
            cat $input.txt > $output.csv
        """
    }
}

run { hello }
