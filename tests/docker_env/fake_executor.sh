#!/bin/bash
#
# Fake cluster executor for Bpipe's custom executor interface (start / status / stop).
# "Submits" a job by running it synchronously, and reports it complete afterwards.
#
case "$1" in
    start)
        id=$(basename "$JOBDIR")
        ( eval "$COMMAND" ); echo $? > "$JOBDIR/fake.exit"
        echo "$id"
        ;;
    status)
        f=".bpipe/commandtmp/$2/fake.exit"
        if [ -f "$f" ]; then echo "COMPLETE $(cat "$f")"; else echo "RUNNING"; fi
        ;;
    stop)
        ;;
esac
exit 0
