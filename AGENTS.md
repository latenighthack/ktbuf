# ktbuf development

Runtime and protoc-gen-kt are separate tools. Validate wire round trips and generated consumer compilation.

Read the build scripts and relevant tests before editing. Source examples:
- `library/src/commonMain/kotlin/com/latenighthack/ktbuf/ProtobufOutputStream.kt`
- `library/src/commonMain/kotlin/com/latenighthack/ktbuf/ProtobufInputStream.kt`

## Dependency development

Released builds do not consult global Maven Local. For paired Fullhouse work, use its `./fh deps resolve` and `./fh deps publish --library NAME`; configure explicit repository paths in Fullhouse's ignored `.fh/workspace.json`. The CLI passes `-PfhWorkspace` and an isolated `-Dmaven.repo.local`. Do not republish different bytes under the same version.

Use the repository Gradle wrapper and inspect target-specific test tasks. Run changed-library tests plus Fullhouse consumer verification for affected JVM, Android, JS, Apple, Linux (x64 and arm64) and Windows (mingwX64) variants. Linux test binaries can be run from macOS with `scripts/run-desktop-native-tests.sh <module> <linuxX64|linuxArm64>`. Builds and generators require separate worktrees for concurrent edits. Never edit generated bindings to fix their source generator.

Publication to external repositories and app/service releases are separate from local validation.
