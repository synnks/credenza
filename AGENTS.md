# Credenza

[`README.md`](README.md) describes the project and its architecture.
Read the relevant source package and its mirrored tests before making changes.

## Functional Design

- Keep AWS SDK parsing and Java collection conversion in `config/reader/`; decoders operate on immutable section data.
- Keep shared validated values in `model/`, SSO cache I/O and JSON decoding in `config/sso/`, and SDK transport in `sso/`.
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
- Keep the top-level README focused on project purpose, architectural responsibilities, and supported behavior rather than implementation details or technology inventories; keep contributor guidance in `AGENTS.md`.
- Use Mermaid for diagrams in documentation.
- Document current behavior and usage in READMEs; keep roadmap notes and change history out.
- Keep documentation edits focused and use semantic lines rather than fixed-width wrapping.

## Testing and Validation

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
