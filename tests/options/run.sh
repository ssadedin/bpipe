source ../testsupport.sh

bpipe run test.groovy -bar 1 > test.out 2>&1

grep -q 'ERROR: One or more pipeline options were invalid or missing' test.out || err 'Did not print expected error message'

grep -q 'bar <arg>   The bar to foo with' test.out || err 'Did not print proper usage'

bpipe run test.groovy -bar 1 -foo 2 foobar.txt > test.out 2>&1

grep -q 'ERROR: One or more pipeline options were invalid or missing' test.out && err 'Printed error message incorrectly'

grep -q '2 => 1' test.out || err 'Did not display option values in output'

# An unknown option should be reported as such, not as the options following it being missing
bpipe run test.groovy -unknown_opt 3 -bar 1 -foo 2 foobar.txt > test.out 2>&1 && err 'Unknown option did not cause failure'

grep -q 'Unrecognized option: -unknown_opt' test.out || err 'Did not report unknown option'

grep -q 'Missing required option' test.out && err 'Incorrectly reported provided options as missing'

grep -q 'bar <arg>   The bar to foo with' test.out || err 'Did not print usage for unknown option'

# Also when all the required options were already parsed before the unknown one
bpipe run test.groovy -bar 1 -foo 2 -unknown_opt foobar.txt > test.out 2>&1 && err 'Unknown trailing option did not cause failure'

grep -q 'Unrecognized option: -unknown_opt' test.out || err 'Did not report unknown trailing option'

true

