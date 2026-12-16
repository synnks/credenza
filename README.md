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
If you run brokers against different AWS configs, assign each broker its own socket and point each client at the intended socket.

### Broker socket

`serve` and `credential-process` default to `~/.credenza/broker.sock`.
Set `"socket"` in `~/.credenza/config.json` to change the default, or pass `--socket PATH` to `serve` and include it in the profile's `credential_process` command.
The flag takes precedence; relative paths are resolved from your home directory in the config file and from the working directory on the command line.

The socket must be on a local filesystem, in a directory you own with mode `0700`.
Any process that can reach the socket can request credentials for any AWS profile the broker supports.

## Troubleshooting

- **Login expired.** Run `aws sso login --sso-session <session-name>` with the session named in the error, then retry the original command.
- **Broker unavailable or socket already in use.** Check whether `serve` is already running and whether the client uses its socket.
  If a crash leaves a socket file behind, confirm no broker is using it before removing the file and restarting `serve`.
- **Wrong account or role.** Check the profile name passed to `credential-process` and its account and role settings in the config used by `serve`.
  If you run multiple brokers, check which socket the tool is using.

## License

[Apache 2.0](LICENSE)
