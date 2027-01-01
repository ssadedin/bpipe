[comment]: <> ( vim: ts=20 expandtab tw=100 spell nocindent nosmartindent filetype=Markdown)

## Secrets

Some commands need sensitive values to run, for example an access token for a web service or
credentials for cloud storage. Bpipe can give these to the commands that need them without
putting the values in your pipeline, in the command text, or in any of the logs and records it
keeps.

Secrets are defined in the `secrets` section of `bpipe.config`, and stages or commands say which
secrets they need:

```groovy
secrets {
    github {
        type = "file"
        path = "~/.secrets/github.env"
    }
}

stages {
    publish_results {
        secrets = ["github"]
    }
}
```

The command run by `publish_results` then has the variables from `~/.secrets/github.env` set in
its environment. Other commands do not.

A `secrets` setting can be put in a `stages` block (applies to every command in the stage) or a
`commands` block (applies to commands run with that configuration name), in the same way as other
command settings such as `walltime`. It can be a single name or a list of names.

Bpipe checks that every secret referred to is defined when the pipeline starts, so a misspelt
name is reported straight away rather than when the stage is reached.

### Secret types

#### file

Reads the values from a file, one `NAME=value` per line:

```
# ~/.secrets/github.env
GITHUB_TOKEN=ghp_abc123
```

The format is the same as for [environment variables](Configuration.md#environment-variables):
values are used literally (quotes are kept and `$` is not expanded), blank lines and lines
starting with `#` are ignored, and values cannot contain line breaks. A relative `path` is
relative to the directory Bpipe is run in, and `~` refers to your home directory.

The file is read each time a command needs it, so changes to it are picked up by commands that
start afterwards. Bpipe logs a warning if other users can read the file; it should normally have
mode 600 (`chmod 600 ~/.secrets/github.env`).

#### aws

Creates temporary AWS credentials for the command, using AWS STS. The credentials expire, so Bpipe
creates them to last for the command's walltime (see [Expiring secrets](#expiring-secrets)).

```groovy
secrets {
    s3_upload {
        type = "aws"
        role_arn = "arn:aws:iam::123456789012:role/pipeline-upload"
        region = "ap-southeast-2"
        lifetime_buffer = "1:00:00"
    }
}

stages {
    upload_results {
        secrets = ["s3_upload"]
    }
}
```

The command receives `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` and
`AWS_CREDENTIAL_EXPIRATION`, which the AWS CLI and SDKs pick up automatically. If `region` is set,
it also receives `AWS_REGION` and `AWS_DEFAULT_REGION`.

| Setting | Meaning |
|---|---|
| `role_arn` | The IAM role the command should act as. Recommended: create a role with only the permissions the command needs. Without it, the command gets temporary credentials with the same permissions as your own IAM user (this needs your own credentials to be long-term IAM user keys). |
| `profile` | The AWS profile (from `~/.aws/config` and `~/.aws/credentials`) whose credentials Bpipe uses to create the temporary credentials. If not set, Bpipe uses the standard AWS sources: `AWS_*` environment variables, the default profile, SSO, or the instance or container role. |
| `access_key`, `access_secret` | Long-term IAM user keys for Bpipe to create the temporary credentials with, instead of `profile` or the standard AWS sources. Either can be a URL to fetch the value from, as for the AWSEC2 executor, eg: `access_key = new URL('https://keys.example.org/access_key/prod')`. If `~/.netrc` has an entry for the URL's host, Bpipe uses it to log in. The values are fetched again each time credentials are created, so keys that are rotated on the server are picked up. Also accepted as `accessKey` and `accessSecret`. |
| `region` | Region for STS, and to set for the command. |
| `external_id` | External ID required by the role's trust policy, if any. Needs `role_arn`. |
| `session_policy` | A JSON policy to restrict the credentials further than the role allows. Needs `role_arn`. |
| `max_lifetime` | The longest time to request credentials for. Defaults to `12:00:00` with `role_arn`, and `36:00:00` without (the STS limits). |
| `endpoint` | An STS endpoint URL to use instead of the default, for example a VPC endpoint. |

Things to be aware of:

* A role only allows sessions up to its *maximum session duration*, which is 1 hour unless it has
  been changed in IAM. If a command's walltime plus `lifetime_buffer` is longer than that, either
  raise the role's maximum session duration or set `max_lifetime` to match it. Bpipe reports an
  error with this advice if STS refuses the request.
* If the credentials Bpipe itself is using are from a role (for example on an EC2 instance, or
  through SSO), STS limits the new credentials to 1 hour ("role chaining"). Set
  `max_lifetime = "1:00:00"` and keep walltimes within it.
* Credentials can be at most `max_lifetime` long. If a command's walltime plus `lifetime_buffer` is
  longer, Bpipe uses `max_lifetime` and logs a warning; if the walltime alone is longer, the
  command fails with an error rather than running with credentials that would expire part way
  through.
* The access key ID of each set of credentials is recorded (as a comment) in the secrets file and
  in `.bpipe/bpipe.log`, and the session name includes the pipeline's process ID, so the commands'
  AWS activity can be found in CloudTrail.

### How secrets reach commands

Secrets are delivered in the same way as [environment variables](Configuration.md#environment-variables)
set with `env`, with some extra protection:

* When a command is submitted, Bpipe writes its secrets to a file, `secrets.env`, in the
  command's directory under `.bpipe/commandtmp/<command id>/`. Only you can read the file
  (mode 600).
* The script that runs the command loads the file into the command's environment and then
  deletes it, before your command starts. If a container is configured, this happens outside the
  container, and the values are passed to the shell inside it through its standard input, so they
  do not appear in `docker inspect`.
* Bpipe also deletes the file when the command finishes, in case the job never started.
* The values are never added to the command text, so they do not appear in `commandlog.txt`,
  `bpipe query`, the saved command records or reports. In test mode (`bpipe test`) and dev mode
  (`bpipe dev`) Bpipe lists the names of the secrets a command would receive, without reading their
  values. If a command in dev mode receives no secrets but some are defined, dev mode says so and
  lists the defined ones, which helps when a `secrets` setting is under the wrong stage or command
  name.
* Secrets are loaded after `env` settings, so a secret replaces an `env` setting with the same
  name.

For the `ssh` and cloud executors, the values are sent to the remote host along with the script
that starts the command. They are never written into the copy of that script Bpipe keeps
(`.bpipe/commandtmp/<command id>/cmd.sh`).

### Expiring secrets

Some types of secret (for example, temporary cloud credentials) are only valid for a limited
time. For these, Bpipe makes sure each command receives values that will stay valid for its
whole `walltime`, and shares them between commands where it can:

* When a command needs the secret, Bpipe reuses the values it issued most recently if they are
  still valid for longer than the command's walltime. Otherwise it issues new values, valid for
  the walltime plus `lifetime_buffer`.
* If several commands start at the same time, the secret is only issued once and the result is
  shared.
* If issuing fails, the error is reported for each command that needs the secret over the next
  30 seconds, without trying again, after which Bpipe tries again.

These settings apply to expiring secrets:

| Setting | Default | Meaning |
|---|---|---|
| `lifetime_buffer` | `1:00:00` | Extra time to allow beyond a command's walltime. Walltime counts from when a job starts, so this needs to cover time spent waiting in a queue. It is also the window during which later commands can share the same values. |
| `default_walltime` | `1:00:00` | Walltime assumed for commands that do not have one set (for example, commands run with the local executor). |

Times are given as `HH:MM:SS` or a number of seconds.

### Limitations

* Pooled executors cannot deliver secrets. A command that requires secrets and is run by a
  pooled executor fails with an error.
* Because the secrets file is deleted once it has been read, a job that is restarted by the
  cluster scheduler itself (for example, Slurm's `--requeue`) fails with a message saying the
  secrets file is missing. Restarts done by Bpipe (such as `bpipe retry`) issue the secrets again.
* Secrets protect values from other users and from Bpipe's own records. They do not protect them
  from other commands you run: once a command has a secret in its environment, it, and anything
  it starts, can read it.
