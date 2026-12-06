# Command environment via a `job.env` file

## Objective

Deliver the environment variables configured with `env { ... }` in `bpipe.config` to commands
through a per-command file (`job.env`) that a Bpipe-generated script loads, instead of
prepending `export K='V'` statements to the user's command text.

This is **phase 1** of a two-step piece of work. Phase 2 adds a `secrets { ... }` feature
(initially minting temporary AWS credentials via STS) that delivers secret values through a
sibling `secrets.env` file, using the same mechanism. Phase 1 deliberately has no secret
handling in it, but it is shaped so that phase 2 only needs to add a second file.

## Why

Today `processors/EnvironmentVariableSetter` rewrites `command.command`:

```
export PERL5LIB='/home/perl/lib'; <user command>
```

Because the rewritten text *is* the command from then on, the variables leak into everything
that records the command:

* `commandlog.txt` (`PipelineContext` writes `command.command` after start)
* the serialized command in `.bpipe/commands/<id>`
* the output fingerprint, `Utils.sha1(command.command + "_" + output)` in `OutputMetaData`
* `bpipe query`, `Tail`, report pages, error messages

It is also not robust: values are wrapped in single quotes without escaping, so a value
containing `'` produces a broken command.

That is tolerable for plain configuration, but it rules out using the same path for secrets,
and it mixes "what the user asked to run" with "how Bpipe set up the environment".

## Design

### 1. Resolution: `EnvironmentVariableSetter` stops editing the command

The processor still runs first in `ThrottledDelegatingCommandExecutor.runProcessors`. It now:

1. resolves the `env` config (`command.processedConfig.env`, already a plain Map — see
   `Command.getConfig`) into an ordered `Map<String,String>`,
2. validates it (see format below) and fails the command with a `PipelineError` if invalid,
3. stores it on the new field `Command.env`.

`Command.env` is serialized with the command (`Command.serialVersionUID` is fixed, so adding a
field is compatible with existing `.bpipe/commands` files). This gives a durable record of the
environment each command ran with, for reproducibility.

### 2. Delivery: the executor writes `job.env` and the command script loads it

Every executor that matters already writes the user's command into a Bpipe-generated script
file and runs that file. The executor writes `job.env` into the command's job directory in
`start()` and puts a small loader at the top of that generated script. `command.command`
itself is never modified.

Writing in `start()` (rather than in the processor) matters because rescheduling calls
`commandExecutor.start()` again without re-running the processors; the file is simply
rewritten from `Command.env`.

Because the loader is in the generated *command* script, it runs in the same shell as the
user's command. Where a container is configured, that script is what runs inside the
container (Docker / Singularity wrappers set `command.shell`, which executors use to run the
script), so the variables are set inside the container without any `docker --env-file` or
`-e` arguments. The run directory is mounted at the same path in both container wrappers,
so the absolute path of `job.env` is valid inside the container.

| Executor | Generated script | Change |
|---|---|---|
| `LocalCommandExecutor` | `.bpipe/commandtmp/<id>/cmd.sh` (piped to the shell by `local-command.template.sh`) | prepend loader to `cmd.sh` |
| `CustomCommandExecutor` (and so `Torque`, `Slurm`, `Pbspro`, and custom script executors) | `.bpipe/commandtmp/<id>/<id>.sh` written in `setEnvironment` | prepend loader |
| `SgeCommandExecutor` | `.bpipe/commandtmp/<id>/cmd` run by `sge-command.template.sh` | prepend loader |
| `LsfCommandExecutor` | command inlined into `cmd.sh` as `(${cmd})` | loader inside the subshell |
| `SSHCommandExecutor`, `AWSEC2CommandExecutor` | `cmd.sh` streamed over `ssh` stdin; user command in a quoted heredoc fed to `${shell}` | outer script writes the file on the remote host via a quoted heredoc; loader at the start of the inner heredoc |
| `GoogleCloudCommandExecutor` | `cmd.sh` streamed over `gcloud compute ssh` | same, file written under `.bpipe/gcloud/` |

Remote paths: SSH uses the same absolute job directory path it already creates for the exit
file; AWS uses its existing `getPipelineTmpDir()` (`/tmp/bpipe-aws/<pid>/<id>`), which the
Docker wrapper already mounts into containers for AWS.

The local copy of `job.env` is always written to `.bpipe/commandtmp/<id>/job.env` as well, as
the record of what the command received.

### 3. Fallback for executors without a generated script

`PooledExecutor` (and the legacy Gridgain / Hazelcast executors) don't have a per-command
script that Bpipe controls in the same way. Pooled commands are out of scope for phase 1, but
must not regress, so for any executor not in the table above `EnvironmentVariableSetter` keeps
the old behaviour of prepending exports to the command — now with values quoted correctly. The
decision is made by `JobEnvironment.supportsEnvFile(executor)`, an explicit `instanceof` list
(a marker interface was avoided because adding an interface to executors without a fixed
`serialVersionUID`, e.g. `SSHCommandExecutor`, would break deserialisation of saved commands).

### 4. File format

`job.env` uses the `docker run --env-file` format, so the same file could be handed directly to
Docker in future (phase 2 may do that for some cases), and its meaning is unambiguous:

* one `KEY=VALUE` per line, split at the **first** `=` (values may contain `=`)
* values are **literal**: no quote processing, no `$` expansion. This matches the old
  behaviour, where each value was single-quoted
* lines starting with `#` and blank lines are ignored; Bpipe writes a header comment
* keys must match `[A-Za-z_][A-Za-z0-9_]*`
* values must not contain newline, carriage return or NUL characters (not representable in
  the format) — rejected with a clear error
* `null` values are written as empty strings

The loader is POSIX `sh` (the local template may fall back to `sh`) and reproduces exactly
those semantics:

```sh
[ -f '/abs/.bpipe/commandtmp/12/job.env' ] || { echo "Bpipe: environment file ... is missing" >&2; exit 1; }
while IFS= read -r __bpipe_env_line || [ -n "$__bpipe_env_line" ]; do
  case "$__bpipe_env_line" in
    '#'*|'') ;;
    *=*) export "${__bpipe_env_line%%=*}=${__bpipe_env_line#*=}" ;;
  esac
done < '/abs/.bpipe/commandtmp/12/job.env'
unset __bpipe_env_line
```

### 5. Code layout

* `bpipe/executor/JobEnvironment.groovy` (new, `@CompileStatic`): `fromConfig`, `validate`,
  `render`, `write(File dir, Map env)`, `loader(String path)`, `scriptWithLoader(...)`,
  `inlineExports(Map env)` (fallback), `supportsEnvFile(CommandExecutor)`, `shellQuote`.
* `Command.env` (new field).
* `processors/EnvironmentVariableSetter`: resolve/validate → `Command.env`; fallback inline.
  Takes the target executor in its constructor, like `StorageResolver`.
* Executors listed above: write the file and add the loader.

### 6. Test mode

`bpipe test` / `-t` previously showed the environment as part of the "would execute" command.
`ThrottledDelegatingCommandExecutor.triggerBreak` now adds a line listing the variable
*names* the command would receive (`with environment variables: A, B`). Values are left out on
purpose, since in phase 2 the same message must not print secrets.

## Behaviour changes users may notice

* `commandlog.txt`, `bpipe query`, and stored commands no longer show the `export` prefix.
* Fingerprints of commands that use `env` change once (the prefix is no longer part of the
  command text); changing an `env` value no longer changes the fingerprint. Fingerprint
  semantics are being revisited separately, so this is accepted.
* Values containing `'` now work; values containing newlines are rejected with an error
  (previously they produced a malformed command).

## Testing

* Unit (`test-src/bpipe/executor/JobEnvironmentTest.groovy`): rendering, validation errors,
  and a round trip that runs the loader in `sh` and `bash` against awkward values (spaces,
  quotes, `$`, `=`, backslashes, trailing whitespace, empty values, non-ASCII), plus the same
  for the inline fallback.
* E2E (`tests/config_command_env/`, Config group): one stage on the local executor and one on a
  fake custom-script executor (exercising the `CustomCommandExecutor` path used by
  Torque/Slurm/PBS). Checks values arrive intact, `job.env` is written, and the variables do
  **not** appear in `commandlog.txt` or in the command text.
* Executors that can't be run here (SGE, LSF, SSH, AWS, GCP) get unit coverage of the generated
  script text where practical, and are otherwise reviewed by reading.

## Out of scope (phase 2 and later)

* `secrets { }`, `secrets.env`, STS minting, lease sharing/renewal and delete-after-read.
* Pooled executor delivery via a file (`pool-command.template.sh`).
* Docker `--env-file` / `-e NAME` passing — not needed while the loader runs inside the
  container; revisit if a case appears where the generated script runs outside it.
* Instance-profile delivery for AWS EC2.

## Status (phase 1 implemented)

Built as described above. Verification:

* `JobEnvironmentTest` (19 tests) and the full unit suite (212 tests) pass.
* `tests/config_command_env` passes (local executor, fake custom-script executor, test-mode
  message, rejection of a multi-line value).
* Checked by hand, not automated:
  * Docker container via the local and the custom-script executor: variables arrive inside
    the container.
  * `SSHCommandExecutor` against a localhost `sshd`: variables arrive through the file
    written by the remote here-document.
* Not run anywhere: SGE, LSF, AWS EC2, Google Cloud (reviewed by reading; AWS uses the same
  script structure as SSH).

Found while testing, not fixed here: a top-level `container { }` block in `bpipe.config`
fails with `NotSerializableException: groovy.util.ConfigObject` when the command is saved,
whether or not `env` is used. The named form (`containers { name { } }` plus
`container = "name"`) works.
