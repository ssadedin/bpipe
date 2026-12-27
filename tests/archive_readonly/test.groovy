hello = {
  check {
    exec "true"
  }
  exec "cat $input > $output"
}

run { hello }
