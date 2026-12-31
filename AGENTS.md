# Credenza

The [README](README.md) describes the user-facing contract. Update it and the affected tests when that contract changes. Use Mermaid for diagrams.

## Invariants

- A request carries a profile name; the AWS config of `serve` determines the account and role. SSO login material stays inside the broker.
- Recheck expiry just before `credential-process` writes JSON: a credential can expire in transit. Expired replies fail with empty stdout.
- Only the holder of the dedicated broker directory's exclusive lock may reclaim `broker.sock` at startup.
  Hold the lock through shutdown and unlink only after a successful close if the socket still matches the file key captured after binding.
- Share credential loads by resolved role source. A client timeout must not cancel a load that other requests can still use.
- Use synthetic test fixtures.
- Construct logs and error messages from explicitly selected safe fields.
  Never expose credentials or raw AWS configuration.
- Derive all Circe codecs from case classes and sealed ADTs.
  Validate domain values separately and avoid string-keyed JSON access in production and tests.

## Ownership

- `aws/config/reader` adapts AWS SDK profiles to immutable data. The decoders decide which profile settings are supported and construct validated domain values.
- `aws/cli` owns host configuration and login-cache access; `aws/sso/sdk` owns AWS transport. Translate infrastructure failures at those boundaries.
- `credentials` owns resolution and cache policy; `credentials/cache` implements caching. `CredentialResolution` wires those resources together.

## Verification

- [CI](.github/workflows/ci.yml) defines the PR checks. The [integration test guide](src/it/README.md) covers running HTTP/TLS tests locally.
- Build the standalone executable with `sbt nativeImage`, using an installed GraalVM JDK selected by `GRAALVM_HOME` or `JAVA_HOME`.
