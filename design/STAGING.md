# Execution-Time File Staging

## Objective

Let Bpipe move a command's files to an alternative location for the duration of the command, and back again, without the pipeline needing to know:

1. Before the command runs, its inputs are staged into a *staging area*.
2. The command text is rewritten so that it reads inputs from the staging area and writes outputs there.
3. After the command succeeds, the declared outputs are moved back to their normal (canonical) locations, where Bpipe's dependency tracking expects them.
4. The staged copies are discarded in every case.

Motivating cases:

- **HPC node-local scratch (first target).** Primary storage is slow and shared; each compute node has fast local SSD (for example `/scratch`). Today users write the copying into the command by hand.
- **S3 staging (second target).** Inputs are uploaded to a bucket *before* the compute instance exists, and tools read them as `s3://` URLs (see the `s3-transfer-mode` branch / `design/S3_TRANSFER_MODE.md`). The aim is for this to be a second staging-area type that works with the AWS EC2 executor with little or no executor-specific code.

Staging is **separate** from the cloud executors' `transfer` (rsync) feature. It runs at the per-command level that every executor goes through (`ThrottledDelegatingCommandExecutor` plus a `CommandProcessor`), not inside any one executor.

### Non-goals (v1)

- Fully dynamic scratch locations (for example `$TMPDIR` set per job). The staging area path is a constant in the config, which in practice is uniform across a cluster.
- Undeclared outputs. Only declared outputs are moved back; anything else written to the staging area is discarded.
- Keeping outputs after a failure. Staged files are always discarded, and Bpipe cleans up failed outputs anyway.
- Derived paths such as `$input.prefix`, or paths built by hand inside the command. These are not rewritten (see *Safety property*).

## Configuration

```groovy
stagingAreas {
    scratch {
        type = 'directory'
        path = '/scratch'
        // optional: extensions of companion files to stage with a referenced input
        // companions = ['.bai', '.crai', '.csi', '.tbi', '.fai', '.dict', '.gzi', '.idx']
    }
}

stagingAreas {
    s3 {
        type = 's3'
        bucket = 'my-scratch-bucket'
        // optional:
        // prefix = 'bpipe'          key prefix
        // region = 'us-east-1'      default: the region setting, AWS_REGION, then us-east-1
        // path = '/tmp'             where outputs are written on the job host before upload
        // cleanup = true            delete the run's objects when the pipeline succeeds
        // profile = 'staging'       credentials profile for Bpipe's own transfers
        // endpoint = 'http://...'   an S3 compatible store
    }
}

// for all commands ...
staging = 'scratch'

// ... or only for I/O-heavy ones
commands {
    sort_bam { staging = 'scratch' }
}
```

`staging` is resolved per command like any other command setting. `stagingAreas` is a separate top-level block, not part of `filesystems`, because every `filesystems` entry is also searched when Bpipe resolves inputs (`StorageLayer.resolve`), and a staging area must not take part in that.

## Design Overview

### Lifecycle

```
ThrottledDelegatingCommandExecutor.doStart
  prepareCommand → runProcessors
      ... existing processors (env, conda, uv, memory, threads, StorageResolver)
      StagingProcessor              ← plans staging, rewrites paths, area.addHooks adds JOB-layer
                                      shell hooks (and host hooks, if the area needs any)
  render layer hooks                ← CommandLayers.render around the final command text
  [test mode break]                 ← bpipe test shows the unstaged command, nothing is moved
  hostHooks.beforeStart             ← none for 'directory'; S3 upload later
  commandExecutor.start
ThrottledDelegatingCommandExecutor.waitFor
  waitWithReschedule
  release resources
  hostHooks.afterComplete           ← none for 'directory'; S3 download later
```

There are two kinds of hook:

- **In-job shell** (prologue and epilogue around the command). These do all the work for a directory area, because node-local scratch only exists on the compute node, for the length of the job.
- **Host side**, run in the Bpipe JVM. These are unused for directory areas. S3 needs them: upload before the instance exists, download after it has been released.

Host hooks are a general mechanism (step 8, see *Host hooks*); the S3 area (step 9) is the first to use them.

### Key Decisions

**1. Staged paths mirror the canonical absolute path under a per-command directory.**
`stagedPath = <area.path>/bpipe-<user>-<pid>-<commandId>/<canonical absolute path>`

This is deterministic when the command is prepared, so the rewritten command contains plain absolute paths and no shell variables, which avoids quoting problems. It is unique across users, runs and concurrent commands on a node, and it is the same layout as the S3 key scheme. Paths get long, which is acceptable.

**2. Only rewrite whole-path tokens, and stage only what was rewritten.**
For each input and declared output, the rendered path (`PipelineFile.toString()`) and its absolute normalised form are replaced in the command text. A path is replaced only where it appears as a whole token, meaning it is bounded by the start or end of the text, whitespace, a quote, or `= , : ; ( ) < > | & \``. All candidates go into one pass, longest first, so that `x.bam` never matches inside `x.bam.bai` and replacements are never rewritten again.

The **inputs that are staged are exactly the ones that were rewritten, plus their companions** (decision 3). Stage inputs that the command never references are not copied. This matters in a stage with several commands, where each command would otherwise copy every input of the stage.

**Safety property:** anything that is not rewritten still points at primary storage and keeps working, just without the speed-up. A path built from parts (`$input.prefix`), or a reference genome passed in a variable, is read from primary storage as before. A declared output whose path was not rewritten is written straight to primary storage, and stage-out simply finds nothing to move.

**3. Companion files (indexes) are staged next to referenced inputs.**
Tools that read `x.bam` from scratch look for `x.bam.bai` or `x.bai` next to it on scratch. Bpipe pipelines often rely on such indexes being present on disk without them being stage inputs. So for each rewritten input, any file that **exists on disk** in the same directory and is named `<name><ext>` or `<name minus last extension><ext>` is also staged, for each `ext` in the area's `companions` list (default: `.bai .crai .csi .tbi .fai .dict .gzi .idx`).

This uses a fixed list of extensions, not a prefix wildcard, so that `x.bam` does not drag in `x.fastq.gz`, `x.sorted.bam` and so on.

**4. Staging is expressed as shell hooks on command layers (see *Command Layers* below).**
A directory area adds one hook to the `JOB` layer. Its *pre* part creates the staging directories and copies inputs in. Its *post* part moves declared outputs back if `$__bpipe_rc` is 0, then always removes the stage directory.

- A failure to stage in or stage out fails the command with a clear message on stderr. Otherwise the command's own exit status is kept.
- Outputs are moved back with `mv` (copy and delete across filesystems) only when the command succeeded. They are always deleted otherwise.

**5. `StagingProcessor` placement.**
It runs after `StorageResolver`, so `{bpipe:...}` storage tokens are already resolved. It rewrites the command text, registers its hooks and requests that the stage directory is mounted into any container; `ThrottledDelegatingCommandExecutor.runProcessors()` renders all hooks around the final text once every processor has run.

**6. Area types are pluggable.**
`StagingArea` (abstract) holds the configured `name`, plus:

- `plan(Command, rewrittenInputs)` → `StagingPlan`: canonical-to-staged path maps for inputs (including companions) and outputs, and the stage directory.
- `String stagedPath(Path canonical, Command cmd)`: how a canonical path is presented to the command (`/scratch/.../abs/path` for a directory; `s3://bucket/prefix/abs/path` for S3 inputs).
- `void addHooks(StagingPlan plan, CommandLayers layers)`: registers the shell hooks that stage files in and out, and a `HostHook` if the area needs work in the Bpipe process (not the directory area).

`StagingAreas.create(name)` builds an area from `stagingAreas.<name>.type` (`directory` → `DirectoryStagingArea`, `s3` → `S3StagingArea`) and calls its `configure(Map)` with the area's entry. S3 inputs map to URLs, while S3 outputs map to a local directory on the job host and are uploaded by a `JOB` post hook (see *Object store staging*).

### Limitations (accepted for v1)

- Derived and hand-built paths are not rewritten (see the safety property).
- A command that installs its own EXIT trap replaces Bpipe's, so stage-out does not run (the outputs are then missing and the command is failed by Bpipe's output checks).
- Free space on scratch is not checked.

## Command Layers

Staging needs shell to run in different places: copying on the compute host, outside any container; and (for S3) work in the Bpipe process itself. Rather than special-casing this, commands get an explicit layer model that any processor can contribute hooks to:

```
HOST   Bpipe JVM                         ← HostHook: beforeStart / afterComplete (step 8)
  └─ executor boundary (SSH, sbatch, local fork)
JOB    job shell on the compute host     ← CommandLayer.JOB hooks
  └─ context boundary (container; step 7)
INNER  where the command runs            ← CommandLayer.INNER hooks
         └─ command text
```

- `bpipe.layers.ShellHook` has `pre` and `post` shell (see its javadoc for the contract). Pre hooks run in registration order and must `exit` non-zero on failure. Post hooks run on any exit, in reverse order, with errexit off, and see and may change the exit status in `$__bpipe_rc`. All hook shell must be POSIX `sh`.
- `bpipe.layers.CommandLayers` (a transient field on `Command`) collects hooks per layer and renders them: each layer that has hooks becomes a subshell with an EXIT trap running its post hooks, then its pre hooks, then the inner layer. A layer with no hooks renders as its inner part unchanged, so commands without hooks are exactly as before.
- The subshell keeps the trap contained. Executors that write the exit status in the same shell after the command (for example the AWS `cmd.sh` heredoc) record it after the post hooks have finished.
- Tested under `bash` and `dash`, with and without `-e`: ordering, exit-status propagation through both layers, a post hook failing the command, a failing pre hook skipping the command while post hooks still run, and heredocs in hooks and command.

### Containers as boundaries (step 7)

Without a container, `JOB` and `INNER` run in the same shell. With one, the container wrapper (`DockerContainerWrapper`, `SingularityContainerWrapper`) is a `bpipe.layers.ContainerBoundary` set on the command's layers instead of replacing `command.shell`. Executors run the command with their usual shell, and the rendered `JOB` layer launches the container with the rendered `INNER` layer fed to the container shell through a quoted heredoc (`<<'BPIPE_CONTAINER_EOF'`). This applies to **all** containerised commands, with or without staging, so there is one launch path.

```
( __bpipe_job_post() {...}; trap ...      ← JOB hooks (only if any), on the job host
  <job pre hooks: stage in>
  case $- in *e*) __bpipe_errexit=-e ;; *) __bpipe_errexit= ;; esac
  docker run -i --init ... -v <run dir> -v <stage dir> image /bin/sh $__bpipe_errexit <<'BPIPE_CONTAINER_EOF'
  <INNER layer: inner hooks + command text>
  BPIPE_CONTAINER_EOF
)
```

Decisions:

- **Mounts.** The boundary mounts the run directory and configured bind storage, as before, plus any path a processor requests with `CommandLayers.addMount()`. The directory staging area requests the command's stage directory (not the area root). The stage-in hook creates it before the container is launched, so docker never creates it as root.
- **errexit.** The docker container shell gets `-e` when the job shell has errexit, which keeps each executor's existing behaviour: local (`bash -e`) unchanged, SSH and AWS (`bash`, no `-e`) unchanged. Cluster executors run the job script with `bash -e`, so docker commands there now get `-e` too (previously none). That matches the documented behaviour and non-container commands. Singularity keeps its unconditional `-e`.
- **`--init` by default for docker.** Without it the container shell is PID 1, which ignores SIGTERM: a signal to the `docker run` client (from `killtree`, `qdel`, `scancel` and so on) was proxied to the container and ignored, so the command kept running. Verified directly: without `--init` a TERM'd container ran to completion; with it the container exited with 143. `init = false` in the container config disables it, and it is not added twice if the user's `options` contain it.
- **Quoting.** Generated values (paths, image, uid) are quoted when they contain shell-special characters. User-configured `options`, `command` and `execOptions` are inserted verbatim, so a value such as `'--network host'` still works as two words, as it did with the cluster executors (which joined `command.shell` with spaces).
- **The AWS `/tmp/bpipe-aws` mount is removed.** It existed only because the SSH and AWS executors write `echo $? > <exit file>` inside the heredoc fed to `command.shell`, which used to put that statement inside the container. With the boundary, it runs in the job shell on the instance. (Verified on an emulated instance in step 10.)
- **What users see.** `ThrottledDelegatingCommandExecutor.runProcessors()` runs the text processors (environment, conda, uv, memory, threads, storage) first and saves the result as `Command.displayCommand`, then runs the layer processors (staging, containers) and renders. Error messages, `bpipe test`, `commandlog.txt`, `bpipe errors`, the report and output meta data use `displayCommand`, so they show the command as before: no container launcher and canonical (unstaged) paths. Executors run `command`.
- **Side effects of running the launcher in the job shell** (all improvements or neutral): the local command template, `use` / `module load` and `post_cmd` now run on the host rather than in the container; the local executor's PID file holds the host PID (it used to hold the container-side PID, so `stop()` could not work); `stop()` runs `killtree` on the host rather than through a new `docker run`.
- **stdin.** The command reads the rest of its script on stdin, as it already did for the local, SSH and AWS executors; cluster executors previously passed a script path instead. A command that reads stdin without redirecting it could consume its own script. Not new for most executors, accepted.

Tests: `test-src/bpipe/processors/ContainerWrapperTest.groovy` runs the rendered output with a fake `docker` on the `PATH` (errexit inheritance, unexpanded command text, exit status, JOB hooks outside / INNER hooks inside, an SSH/AWS-style enclosing heredoc recording the exit status). Functional tests with real docker (skipped when docker is unavailable): `docker_basic`, `docker_fail`, `docker_staging` (area outside the run directory, so only the stage mount makes it visible; verified to fail without the mount), `docker_custom_executor` (cluster-style script executor).

Stopping was **not** functionally tested: in the development sandbox `ps` cannot see the pipeline's processes, so neither `bpipe stop` nor `killtree` work there for any command, containerised or not.

### Host hooks (step 8)

`bpipe.layers.HostHook` is work in the Bpipe process around a command: `beforeStart(Command)` and `int afterComplete(Command, int exitCode)`. Processors add them with `CommandLayers.addHostHook()`, next to their shell hooks, and `ThrottledDelegatingCommandExecutor` runs them. They are generic: nothing in the executor knows about staging. The contract is in the `HostHook` javadoc; it mirrors the shell hooks:

- `beforeStart` runs in registration order, after the command is prepared and after the `bpipe test` break (so test mode moves nothing), and outside the job launch lock, because uploads can be slow. A hook that throws stops the command from starting; the stage fails with `Command <id> could not be started because <hook> failed: <message>`, and the command's resources are released.
- `afterComplete` runs in reverse order once the executor reports an exit status, **after** the command's resources are released, so host-side work (downloads) does not hold compute resources. It gets the exit status and returns the one to report, so it can fail the command like a shell post hook setting `$__bpipe_rc`. A hook that throws fails the command (if it had not failed already), its error is written to the command's output, and the other hooks still run.
- `afterComplete` runs for every hook whose `beforeStart` was called, including one that threw and every hook started before the executor failed to start the command, so partial work can be cleaned up. It runs at most once.
- It does **not** run if waiting for the command throws (for example Bpipe is shut down while the command runs), because the command may still be running and its outputs are not ready.
- **Resume.** The hooks and how many were started (`HostHooks`) are a persisted field of the `ThrottledDelegatingCommandExecutor`, which is saved with the command. A Bpipe process that resumes a running command and waits for it completes the hooks started by the earlier process. Hooks must therefore be serializable and keep their state in fields.
- Commands without host hooks keep `hostHooks` null: nothing extra is saved or run.

`StagingArea.beforeStart` / `afterComplete` (unused placeholders from the prototype) are removed: an area that needs host-side work adds a `HostHook` in `addHooks`.

Tests: `test-src/bpipe/layers/HostHooksTest.groovy` (ordering, exit status, failures, run-once, serialization) and `test-src/bpipe/executor/ThrottledDelegatingHostHookTest.groovy` (around a fake executor: start and wait order, deferred commands, changed exit status, failing hook, failing executor start, test mode, no hooks, and a command reloaded from its saved state completing its hooks). There is no functional test yet because no area uses host hooks; the S3 area will (step 9).

### Object store staging (step 9)

```
HOST  beforeStart:   delete leftover objects at the output keys; upload inputs (+ companions), deduplicated
JOB   pre:           export AWS_REGION, AWS_DEFAULT_REGION [, AWS_ENDPOINT_URL]; mkdir output dirs under the stage dir
INNER pre:           the same exports (a container does not inherit the job shell's environment)
      command:       reads s3://bucket/<prefix>/<canonical path>, writes <path>/bpipe-<user>-<pid>-<id>/<canonical path>
JOB   post:          if rc = 0: aws s3 cp each output that exists to its key (failure → rc 1); rm -rf the stage dir
HOST  afterComplete: if rc = 0: download each output that has an object, atomically, to its canonical path
pipeline succeeded:  delete every object the run used (unless cleanup = false)
```

Classes: `ObjectStore` (interface: `toUrl`, `stat`, `upload`, `download`, `delete`, `remoteUploadCommand`, `remoteEnvironment`), `S3ObjectStore` (AWS SDK v2: `S3TransferManager` over an `S3AsyncClient` with multipart enabled, because a single request cannot upload more than 5GB; `DeleteObjects` in batches of 1000; path-style access and no optional checksums for a custom `endpoint`), `ObjectStoreStagingArea` (generic hooks and key layout), `S3StagingArea` (`type = 's3'`: configuration), `ObjectStoreTransfers` (process-wide deduplication and cleanup). Carried over from `design/S3_TRANSFER_MODE.md`:

- **Key layout:** `<prefix>/<canonical absolute path>`, so the same file is the same object across commands and runs. `prefix` defaults to `bpipe`.
- **Deduplication:** uploads set `bpipe-size` and `bpipe-mtime` metadata, and are skipped if the object's metadata matches the local file (including in later runs, for example after `bpipe retry`). Within a run, commands sharing an input wait on one upload (a `FutureTask` per store, key and file version), and a downloaded output is recorded as matching its object, so it is not uploaded again when a later staged command reads it.
- **Cleanup:** objects used by the run (inputs and outputs) are deleted when the pipeline succeeds (a `PipelineEvent.FINISHED` listener), and kept after a failure for reuse. A bucket lifecycle rule on the prefix is still recommended for abandoned runs. `cleanup = false` keeps them.
- **Outputs only travel when the command succeeds,** as with directory staging. An output the command did not create is skipped (Bpipe's output checks report it). Leftover objects at output keys are deleted before the command starts, so a stale object from an earlier run is never downloaded as an output.

New decisions:

- **Upload of outputs happens in the job, before it ends,** so the job's resources (for example a cloud instance) can be released before Bpipe downloads them. Bpipe downloads in `afterComplete`, which runs after the command's resources are released.
- **Credentials are never written into jobs or saved commands.** The Bpipe process uses the area's `profile`, else the top-level `accessKey`/`accessSecret` (as for the EC2 executor), else the AWS SDK default chain. On the job host, `aws` and the command's tools use their own credentials (an instance profile on EC2, the user's configuration on a cluster). `S3ObjectStore` keeps only the profile name; the client is transient.
- **Environment in both layers.** The region (and the endpoint, if set) is exported in the `JOB` layer, for `aws s3 cp`, and in the `INNER` layer, because a container does not inherit the job shell's environment.
- **`endpoint`** supports S3 compatible stores (MinIO, Ceph), and is what makes the functional test possible without AWS.
- **Region** defaults to the configuration's `region` (normally the EC2 executor's), then `AWS_REGION` / `AWS_DEFAULT_REGION`, then `us-east-1`. Without an endpoint the client enables global bucket access, so a bucket in another region still works (at a cost).

Tests: `test-src/bpipe/staging/ObjectStoreStagingTest.groovy` uses a `LocalDirObjectStore` (a directory as a bucket; its URLs are paths, and its remote upload is `cp`), running the generated job shell under `bash`, `bash -e` and `sh -e` with the host hooks: the full cycle including a companion index, a failed command, failures to upload (job host) and download (Bpipe) and to upload an input, a stale output object, deduplication (within a run, across runs, concurrent, of a returned output), and cleanup on success, failure and with `cleanup = false`; plus S3 configuration, upload command and environment. Functional test `tests/staging_s3` (skipped without docker): an `adobe/s3mock` server, with `aws` run from the `amazon/aws-cli` image; the staged command reads its input and companion index from `s3://` URLs, the output comes back, the scratch directory and the bucket are empty after success, and a re-run is up to date. Verified to fail when `cleanup = false`.

The AWS EC2 executor and a tool reading S3 inside a container are covered by step 10.

### S3 staging on EC2 (step 10)

Validated without an AWS account: LocalStack emulates S3 and the EC2 API, and a container running sshd stands in for the instances. Everything Bpipe does is real (SDK calls, ssh, the rendered job); only the far end is emulated. This needed an `ec2Endpoint` option on the executor.

Changes that turned out to be needed:

- **`transfer` is turned off for commands staged in an object store** (`ObjectStoreStagingArea.prepare()`). They cannot coexist: the executor fetches outputs from their canonical paths on the instance, where a staged command never writes them, so the command failed with status -1 after succeeding. It would also send inputs over ssh that the command reads from S3. Inputs that are not staged because the command does not reference them as files (for example directories) are therefore not sent either. `transfer` still applies to unstaged commands, and to directory areas, which need the files at their canonical paths on the instance.
- **`instanceProfile` is required** for a command staged in S3 on a new EC2 instance. Connecting to an existing instance (`instanceId`) is not checked, because it may already have one. Instances from an executor pool are not checked either.
- **Metadata hop limit.** Commands with a `container` launch instances with `HttpPutResponseHopLimit = 2`, so tools in a container can get the instance profile's credentials. `metadataHopLimit` overrides it. Commands without a container keep the default.
- **`aws` is checked for before the command runs** (when it has outputs), on any executor, so a missing tool does not waste the run.
- **Region warning**, once per bucket, if the bucket is not in the command's region. Skipped for a custom `endpoint`, and if the bucket's location cannot be read.

`StagingArea.prepare(Command, CommandExecutor)` is the new extension point for checks and configuration changes that depend on the executor.

Tests: `tests/staging_s3_ec2` (skipped unless docker and the LocalStack image are available): a staged command on an instance that shares no files with Bpipe, a staged command in a container on the instance, and a local stage using the result, all with `transfer = true`; instances terminated; bucket and stage directory empty; and a failing command reporting its exit status. Verified to fail when `transfer` is not turned off. Unit tests in `ObjectStoreStagingTest` and `AWSEC2CommandExecutorTest` cover the checks and the launch request.

**Still only provable on real AWS:** that credentials from an instance profile reach `aws` and a tool in a container (the emulated instance has a credentials file, and the container gets them from its options; the tests check that the hop limit is *requested*, not its effect), IAM permissions, and the bucket region lookup (unit tested with a stub).

### Environment and secrets in containers

Executors deliver a command's `env` settings and secrets in files (`job.env`, `secrets.env`) that a loader at the top of the job script reads (`JobEnvironment`, `JobSecrets`). That loader runs in the job shell, which is outside the container, so for a command with a `ContainerBoundary`:

- The loader only reads the files, into an unexported shell variable. Nothing is exported in the job shell, so settings meant for the container (`PATH`, `HOME`) do not affect the docker or singularity client.
- The boundary passes the variables in front of the container's script, on its stdin. Passing them as `-e` options would show secret values in `docker inspect`, and mounting the files would need them to be readable by the container's user, and mounted for remote executors.
- `JOB` hooks (for example `aws s3 cp` of outputs) therefore do not see `env` or secrets of a containerised command. They do for other commands.

Tests: `ContainerWrapperTest`, and `tests/docker_env` (local and custom executors).

### Stub outputs (`--stubs`)

Stub outputs (`bpipe.StubOutputs`, `Command.stubPlan`) replace a command with a copy of files provided by the user. They are handled before host hooks start, so nothing is uploaded for a command that will not run, and they show and record `displayCommand`. The feature was first called *staged outputs*, and was renamed to avoid confusion with staging. Tested by `tests/stub_outputs_staging`.

## Implementation Checklist

- [x] **1. Config + `StagingArea`/`StagingAreas`/`DirectoryStagingArea` + path mapping.** Unit tests: staged path layout, relative/absolute/`..` normalisation, unknown area or type errors.
- [x] **2. `StagingPathRewriter`** (pure string logic, returns the rewritten text and the set of files that matched). Unit tests: token boundaries, `x.bam` vs `x.bam.bai`, `I=x.bam`, `>out.txt`, quoted paths, relative and absolute forms, no double rewrite, `$input.prefix`-style text left alone.
- [x] **3. Companion detection** from disk. Unit tests with temp dirs: `x.bam.bai`, `x.bai`, `ref.fa.fai`, `ref.dict`, no wildcard matches.
- [x] **4. Directory wrapper generation.** Unit tests that **run the generated script with bash** against temp dirs: success moves outputs back and removes the stage dir; command failure, an explicit `exit 3` and `bash -e` failure all keep the status, discard staged files and leave no canonical output; stage-in failure gives a clear error.
- [x] **5. `StagingProcessor` wired into `ThrottledDelegatingCommandExecutor.runProcessors()`**, plus the container check. Functional tests:
  - `tests/staging_scratch`: a staged stage and an unstaged stage in one pipeline; the output is correct; stdout shows the command saw scratch paths; a companion index was present on scratch; the stage dir was removed; a re-run skips both stages.
  - `tests/staging_scratch_fail`: the command fails; the stage dir is removed; no canonical output.
- [x] **6. Command layer model.** `ShellHook`, `CommandLayer`, `CommandLayers` (rendering), rendered in `runProcessors()`; directory staging moved from a hand-built wrapper onto a `JOB` hook. Unit tests in `test-src/bpipe/layers/CommandLayersTest.groovy`.
- [x] **7. Containers as layer boundaries** (see *Containers as boundaries*). Docker functional tests added first and run against the old code as a baseline (`docker_basic`, `docker_fail` passed; stopping was found not to work). Docker / Singularity are `ContainerBoundary`s for all containerised commands; stage directory mounted automatically; staging + container restriction lifted; `--init`; `displayCommand` for user-facing text; AWS mount removed. Singularity is covered by unit tests only (not installed in the sandbox).
- [x] **8. Host hooks** (`beforeStart` / `afterComplete`) in `ThrottledDelegatingCommandExecutor` (see *Host hooks*).
- [x] **9. S3 area:** the `ObjectStore` abstraction, `S3StagingArea` (upload in `beforeStart`, `aws s3 cp` of outputs as a `JOB` post hook, download in `afterComplete`), and cleanup on pipeline success (see *Object store staging*). Area configuration moved into `StagingArea.configure(Map)`.
- [x] **10. Validate S3 staging with the AWS EC2 executor**, emulated with LocalStack and an sshd container (see *S3 staging on EC2*): `transfer` turned off for staged commands, `instanceProfile` and `aws` checks, metadata hop limit, region warning, `ec2Endpoint` option. Not yet run on real AWS.
- [x] **11. Docs:** `docs/Guides/Staging.md`, with additions to `AWS.md` and `Containers.md`.

### Prototype notes (steps 1–5)

- Code: `bpipe.staging.{StagingArea, StagingAreas, DirectoryStagingArea, StagingPlan, StagingPlanner, StagingPathRewriter, Companions}` and `bpipe.processors.StagingProcessor` (registered after `StorageResolver` in `ThrottledDelegatingCommandExecutor.runProcessors()`).
- `StagingProcessor` keeps the `area` and `plan` it applied, ready for the host-side hooks in step 6.
- Inputs are only candidates if they are regular files on local storage when the command is prepared; directories and missing files are left unrewritten.
- `staging` works from both the `stages { }` and the `commands { }` config blocks (covered by `tests/staging_scratch` and `tests/staging_scratch_fail` respectively).
- Staged paths are long (stage dir + full canonical path), for example `/scratch/bpipe-alice-1234-7/home/alice/project/x.bam`. This is harmless, but it shows in logs and in `bpipe test` output.

## Open Points

- Container support: done (step 7). Staging runs in the `JOB` layer, outside the container, and the stage directory is mounted into it.
- Functional test of stopping a containerised command, on a system where `ps` works.
- User-configurable hooks (for example `pre_command` / `post_command` for the `JOB` or `INNER` layer, generalising the template-only `post_cmd`): not yet in scope.
- `bpipe test` shows the command before staging (canonical paths), via `displayCommand`. The staged command is in the Bpipe log.
- Reconnecting to a running command after Bpipe restarts: harmless for directory areas (all in-job). Host hooks complete when the resumed command is waited for (step 8). But a command that **finished while Bpipe was not running** is not waited for on resume (`waitForResumableOutputs` treats it as complete), so its `afterComplete` never runs. For S3, its outputs stay in the bucket and are not downloaded, so Bpipe's output checks then fail the stage, and a re-run repeats the command. Not yet handled: it needs the resume path to wait for (or otherwise collect the exit status of) completed commands that have started host hooks, which changes resume behaviour for every executor and needs testing on them.
- Credentials for tools reading S3 inside a container off EC2 (for example on a cluster with keys in the user's environment): the container does not get the user's AWS environment or `~/.aws`. Users can pass them through container options for now.
