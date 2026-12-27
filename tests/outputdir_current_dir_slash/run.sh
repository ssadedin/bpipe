source ../testsupport.sh

run

grep -q "Pipeline Succeeded" test.out || err "Pipeline failed when output.dir was set to ./"

exists outputdir_current_dir_slash.txt

true
