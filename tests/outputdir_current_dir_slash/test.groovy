// output.dir = "./" means the current directory, the same as output.dir = "."
// It used to be turned into the absolute path "/outputdir_current_dir_slash.txt"
write_here = {
    output.dir = "./"

    produce("outputdir_current_dir_slash.txt") {
        exec """
            echo hello > $output
        """
    }
}

run { write_here }
