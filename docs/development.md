# Development commands

Use `./dev setup`, `./dev build`, `./dev test`, `./dev package`, and `./dev clean`.
Use `./dev --dry-run build` to inspect the command before execution.
The adjacent `dev-setup` repository provides these workspace commands.

The wrapper enters the Ubuntu Distrobox and runs `nix develop` with the committed
`flake.lock`. The flake selects JDK 17 and Android API 37. The Gradle wrapper
selects Gradle 9.5.0. Setup does not update dependencies or publish artifacts.

The Gradle init script in `dev-setup` places generated files under
`~/.cache/dev/<project>-<checkout-id>/ubuntu/gradle/<module>/`. Native Gradle
commands retain their default output directories. Project `.gradle/` state stays
local and is excluded from Koofr. Do not set `sdk.dir` to an obsolete SDK path in
`local.properties`; Nix supplies `ANDROID_HOME` and `ANDROID_SDK_ROOT`.

`test` runs JVM tests and Android lint. It does not verify a real device.
Use the project's documented device test and install commands with an explicit
`ANDROID_SERIAL`. `run` reports this requirement without installing anything.

Keep release signing keys, source artwork, dependency verification metadata,
and existing lockfiles. `clean` removes only marked compiler output in the
external cache. Keep selected finished packages in `../Releases/` in the
workspace. See the workspace `DEVELOPMENT.md` for backup and Git conventions.

The workspace command uses `--option sandbox relaxed` for Nix inside Distrobox.
This avoids a failed DNS bind mount during verified SDK downloads. Nix still
checks download hashes and isolates ordinary source builds. This setting applies
only to these commands; it does not change the host Nix configuration.
