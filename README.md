# Credenza

Credenza lets local development tools share temporary AWS role credentials from a single AWS CLI sign-in to IAM Identity Center (SSO).
Tools that support AWS `credential_process` can use the broker.

## Install

Install with Homebrew on macOS:

```sh
brew install synnks/tap/credenza
```

## Quickstart

This example uses an existing `[sso-session Work]` entry in your AWS config.
If you don't have a named session yet, [set one up with the AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/cli-configure-sso.html).

1. Sign in to your session and leave the broker running in the foreground:

   ```sh
   aws sso login --sso-session Work
   credenza serve
   ```

2. Add a profile to `~/.aws/config`, using your own session, account, role, and service region:

   ```ini
   [profile my-profile]
   credenza_sso_session = Work
   credenza_sso_account_id = 111122223333
   credenza_sso_role_name = DeveloperAccess
   region = eu-west-1
   credential_process = credenza credential-process --profile my-profile
   ```

   The tool that runs `credential_process` needs `credenza` on its `PATH`.
   If you're converting an existing SSO profile, replace `sso_session`, `sso_account_id`, and `sso_role_name` with their `credenza_` equivalents.
   Leave the shared `[sso-session …]` section as it is.
3. Verify the profile from another terminal:

   ```sh
   aws sts get-caller-identity --profile my-profile
   ```

   Check `Account` and `Arn` before selecting `my-profile` in your tool.

## How it works

The AWS CLI handles sign-in and maintains the SSO login cache.
When a tool needs credentials, it runs the profile's `credential_process` command, which sends the profile name to `serve` over a Unix socket.
The broker uses the cached SSO login to obtain temporary credentials for the requested role, reuses them across tools, and renews them on demand.

## Configuration

### AWS profiles

Credenza supports roles backed by named SSO sessions.
To use the default profile, change `[profile my-profile]` to `[default]` and pass `--profile default` in the `credential_process` command.

The running broker resolves profile names against its own AWS config.
Set `AWS_CONFIG_FILE` in the environment that starts `serve` if the broker should use a file other than `~/.aws/config`.
If you run brokers against different AWS configs, point each client at the intended broker directory.

### Broker directory

`serve` and `credential-process` use `~/.credenza/run` by default.
To change it, pass the same `--broker-dir DIR` to both commands.
Use an absolute path if the commands run from different working directories.
`--broker-dir` replaces `--socket`, and Credenza no longer reads `~/.credenza/config.json`.

Reserve a separate directory for each broker.
Choose a short path on a local filesystem under a parent directory other users cannot modify.
Let Credenza create the directory or provide one with permissions `0700`.
The broker directory itself cannot be a symbolic link.
Any process that can reach the socket can request credentials for any AWS profile the broker supports.

## Troubleshooting

- **Expired or invalid login.** Run `aws sso login --sso-session <session-name>` with the session named in the error, then retry.
- **Broker unavailable.** Check that `credenza serve` is running and both commands use the same [broker directory](#broker-directory).
  After a crash, restart `credenza serve` with the same options to recover automatically.
- **Wrong account or role.** Check the profile name passed to `credential-process` and its account and role settings in the config used by `serve`.
  If you run multiple brokers, check which broker directory the tool is using.

## License

[Apache 2.0](LICENSE)
