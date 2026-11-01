#!/bin/bash
# Minimal custom executor: runs the command in the background, as a cluster job would
if [ "$1" == "start" ];
then
  bash -c "if $COMMAND ; then echo 0 > $$.exit.txt ; else echo 1 > $$.exit.txt; fi" &
  PROCID=$!
  echo $PROCID
  echo $$ > $PROCID.id.txt
elif [ "$1" == "status" ];
then
  SHELL_PROC_ID=`cat $2.id.txt`
  if [ -f $SHELL_PROC_ID.exit.txt ];
  then
    echo "COMPLETE "`cat $SHELL_PROC_ID.exit.txt`;
  else
    echo "RUNNING"
  fi
elif [ "$1" == "stop" ];
then
  kill $2
else
  echo "Unknown command $1" 1>&2
  exit 1
fi
