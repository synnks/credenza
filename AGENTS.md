# Credenza

[`README.md`](README.md) describes the project and its architecture.
Read the relevant source package and its mirrored tests before making changes.

## Functional Design

- Keep AWS SDK parsing and Java collection conversion in `config/reader/`; decoders operate on immutable section data.
- Keep shared validated values in `model/`, host configuration and login storage in `awscli/`, and SDK transport in `sso/`.
- Keep application contracts, resolution, and pure cache/recovery policy in `credentials/`; implement caching in `cache/` and compose resources in `CredentialResolution`.
- Translate infrastructure exceptions at their adapter boundary; accumulate independent validation errors inside a single operation failure.
- Protect sensitive leaf values and raw inputs in diagnostic representations; avoid redundant aggregate redaction.
- Bind configuration keys to their value types through `Field[A]`, and construct domain values through their validated constructors.
- Compose independent validation with Cats; use sequential validation when a lookup depends on a decoded value.
- Keep provider-support policy in the SSO decoders, separate from configuration-key metadata.
- Use synthetic configuration fixtures. Keep credential values and raw configuration text out of errors, logs, and diagnostic representations.

## Build and Code Style

- Keep the build as a single sbt project. Add dependencies and abstractions when the current work needs them.
- Target Scala/JVM with GraalVM Native Image for standalone distribution.
- Put project settings in `build.sbt` and sbt plugins in `project/plugins.sbt`.
- Use Scalafmt for both source and build files; follow the surrounding code for conventions the formatter does not cover.
- Keep supporting type aliases in the companion object of their owning type.
- Use algebraic data types and pattern matching instead of `isInstanceOf` checks or casts; use typed exception assertions in tests.
- Keep the top-level README focused on project purpose, architectural responsibilities, and supported behavior rather than implementation details or technology inventories; keep contributor guidance in `AGENTS.md`.
- Use Mermaid for diagrams in documentation.
- Document current behavior and usage in READMEs; keep roadmap notes and change history out.
- Keep documentation edits focused and use semantic lines rather than fixed-width wrapping.

## Testing and Validation

- Default to deterministic tests: use explicit examples for boundaries, regressions and precedence, exhaustive tables for small finite case sets, and controlled effects for lifecycle and concurrency.
- Use ScalaCheck only for domain invariants over meaningful input variation or state sequences that can expose defects beyond concise examples, with independently specified expectations.
- Keep deterministic tests in `*Tests.scala` and properties in `*Properties.scala`; add generators only where needed.

Use an sbt runner and a JDK; the build has been verified with JDK 25.
Scala and sbt versions are pinned in `build.sbt` and `project/build.properties`.
Native-image validation requires an installed GraalVM JDK selected by `GRAALVM_HOME` or `JAVA_HOME`; report a missing toolchain rather than installing it.

Start with the smallest affected test suite during development.
- Compile with `sbt compile`.
- Use `sbt test` for incremental testing: sbt 2 runs suites that are new, previously failed, or affected by changes.
- Format source and build files with `sbt --server --batch "; scalafmtSbt; scalafmtAll"`.

Before opening a PR with code or build changes, run:

```sh
sbt --server --batch "; scalafmtSbtCheck; scalafmtCheckAll; compile; testFull"
```

`testFull` runs the complete suite without reusing cached test results.
For HTTP/TLS changes, also run `sbt --server --batch integrationTest` as described in `src/it/README.md`.
For documentation-only changes, check links and run `git diff --check`.
Review the diff and report which checks ran.

## Agent Configuration

- Shared agent configuration belongs in `AGENTS.md` and `.agents/`.
- Vendor-specific configuration such as `.claude/`, `.cursor/`, and `.opencode/` stays local and gitignored.
