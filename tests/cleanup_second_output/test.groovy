
make = {
    produce("out.bam", "out.bai") {
        exec "cat $input.txt > $output1; cat $input.txt > $output2"
    }
}

clean = {
    cleanup "bai"
}

run { make + clean }
