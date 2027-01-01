# Stub Outputs

When developing or testing a pipeline it is often useful to skip steps that
take a long time or a lot of compute, or to present a downstream stage with a
particular kind of data (for example, a sample that fails QC) without needing
real end-to-end data that produces it. Bpipe supports this with *stub
outputs*: a directory of files that are copied into place instead of running
the commands that would create them.

## Usage

```bash
bpipe run --stubs <dir>[,<dir>,...] pipeline.groovy <inputs...>
```

The `--stubs` option is accepted by every command that runs a pipeline,
including [execute](../Commands/execute.md), [test](../Commands/test.md) and
[retry](../Commands/retry.md). Stub directories can also be set in
`bpipe.config`:

```groovy
stubs {
    dirs = ['test_data/qc_fail']
}
```

If you use `--stubs`, the directories in `bpipe.config` are ignored.

Stub files do not have to be empty or fake. They can be real outputs saved from an earlier run,
or realistic data that you prepared to test a particular case.

Dev mode can also stub a stage: you type `stub`, or `stub <file>`, when it pauses at the stage.
Use that when you are working interactively, and `--stubs` when you want the same files used
every time.

## How it works

A stub directory mirrors the directory structure that the pipeline sees from
the directory it runs in. When Bpipe is about to execute a command, it looks
up each of the command's outputs, by its path relative to the run directory,
in each stub directory in turn:

* if *all* of the command's outputs are found, the command is not executed.
  Instead the stub files are copied into place and the command that would have
  run is printed, eg:

        Stage align in branch s1 using stub outputs from /data/test/stubs instead of executing:

                bwa mem -t 4 ref.fa s1.fastq | samtools view -bS - > s1.align.bam

* if *some* of the command's outputs are found, a warning is printed and the
  command runs normally, since a mix of stubbed and real outputs from one command
  is unlikely to be consistent
* if none are found the command runs normally

So for a pipeline run in `/work/run1` that would create `/work/run1/align/s1.bam`,
the stub file would be `<stub dir>/align/s1.bam`. A directory output is
satisfied by a stub directory, whose contents are copied.

When more than one stub directory is given, the first one containing a file
wins. This lets you layer a small directory of special cases (eg: a QC failure)
over a baseline set of stub files:

```bash
bpipe run --stubs test_data/qc_fail,test_data/baseline pipeline.groovy s1.fastq
```

Commands that have no outputs (for example, most [checks](../Language/Check.md))
are always executed, so they run against the stub data. This is what makes
stubbing useful for testing how a pipeline reacts to particular data.

### What is still exercised

Only the execution of the command itself is skipped. Everything else Bpipe does
to prepare a command happens as normal: configuration is resolved, resources
are allocated (including waiting for them under `-n`, `-m` and `uses`),
`$threads` and `$memory` are assigned, and environment, conda/uv and container
wrapping are applied. Errors in any of these surface just as they would in a
real run, and the printed command is the fully resolved one. The copy itself is
always run locally, even if the command is configured for a cluster or cloud
executor.

## Wildcard Outputs

Outputs specified with a wildcard, either as a glob (eg: `produce("*.vcf")`) or as a regular
expression (eg: `produce(~"chr[0-9]+.vcf")`), have no single file name to look up. Instead,
**every file in the stub directory that matches the wildcard** is treated as a stub output
of the command. The directory part of the output is matched literally, as for other outputs, so
for a stage with `output.dir = "calls"` and `produce("*.vcf")`, all the `.vcf` files in
`<stub dir>/calls` are copied into `calls`.

A wildcard is considered stubbed if at least one file matches it. As with other outputs, a
command is only stubbed if *all* its outputs are stubbed, including any explicit outputs declared
alongside the wildcard. When several stub directories are given, the first one that has any
match supplies all the matched files: matches are not merged across stub directories, so a
directory listed first can present a smaller set of files than one listed after it.

The files matched by the wildcard then become the stage's outputs in the usual way, so the
set of stub files does not need to be the same as the files the real command would create.
Index files of the matched files are copied too (see below).

Since Bpipe does not know which files a wildcard command would create, some of this is
necessarily approximate:

* existing files that match the wildcard but are not in the stub directory (eg: from an
  earlier real run) are not removed. They are picked up as outputs of the stage along with
  the stub files, and Bpipe prints a warning about them when it stubs the command
* all the commands inside a `produce` with a wildcard share the wildcard as an output. So
  if the wildcard is stubbed, each of those commands is stubbed as long as its other outputs
  are, and the matching files are copied once for each command
* stub files remain in place after a run without stubbing. If the real command does not
  create a file with the same name, the stub copy still matches the wildcard, so it is
  passed downstream with the real outputs. Because it is still marked as stubbed, the stage
  also runs again on every run. Remove such files by hand (or remove all of the stage's
  outputs) when switching from a stubbed run to a real one
* wildcard outputs in a `produce` without a closure are not stubbed


Many tools write an index file alongside their output, often without declaring it as an output
of the stage. For example, a stage might run `samtools index` on the BAM it creates in the same
command. When a command is stubbed, Bpipe also copies known index files for each of its outputs,
if they are present **in the same stub directory** as the output. They do not need to be
declared outputs.

For each index extension, Bpipe looks for both common naming forms: the extension appended to
the full file name (`sample.bam.bai`) and the extension replacing the file's own extension
(`sample.bai`). Index files are copied after the file they index, so they are never older than it.
A missing index file is not an error.

The default index types are:

| Output extension | Index extensions |
|---|---|
| `bam` | `bai`, `csi` |
| `cram` | `crai` |
| `vcf` | `idx` |
| `vcf.gz` | `tbi`, `csi` |
| `bcf` | `csi` |
| `bed.gz`, `gff.gz`, `gff3.gz`, `gtf.gz` | `tbi` |
| `fa`, `fasta` | `fai` |
| `fa.gz`, `fasta.gz` | `fai`, `gzi` |

When an output matches several extensions, the longest wins (for example, `vcf.gz` rather than `gz`).

To add or change index types, set `stubs.indexes` in `bpipe.config`. Your entries are merged
with the defaults by extension, so you only need to list what is different. An empty list turns
off index copying for that type:

```groovy
stubs {
    indexes = [
        dat: ['didx'],    // add a new type
        bam: ['bai'],     // only copy .bai (not .csi) for BAM files
        cram: []          // never copy CRAM indexes
    ]
}
```

The copied index files are listed after the stub message:

```
Stage align using stub outputs from /data/stubs instead of executing:

        bwa mem ... | samtools sort -o sample.bam - && samtools index sample.bam

        (also copying stub index files: sample.bam.bai)
```

In test mode (`-t`), they are listed after the `(outputs would be copied ...)` line as
`(with index files: ...)`.

**Note**: index files are not outputs, so Bpipe does not track them for dependencies. If you
change only a stub index file, it is not copied again until the file it indexes is re-stubbed
(for example, after you change the stub file or remove the output).

## Stub outputs in later runs

Outputs created from stub files are recorded as such in Bpipe's output meta
data. A later run that does not stub them from the same directory treats them as
out of date and runs the real commands, so dummy data never silently flows into a
real run. Similarly, with stubbing enabled an output is re-copied if its stub
file is modified, or if the output was previously created by running the real command.

## Limitations

* only outputs inside the run directory, on local storage, can be stubbed
* outputs specified as wildcards are stubbed using every matching stub file (see
  [Wildcard Outputs](#wildcard-outputs))
* stubbing is decided per command: a stage that runs several commands can have
  some of them stubbed and others executed
