# Changelog

All notable changes to `kotachi` are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Changed

- The Gradle plugin works with isolated projects, and says so on the Plugin Portal: each project's model
  task reads only that project, and kotachi joins the projects' models itself. The plugin now needs
  Gradle 8.8 or newer; the command-line tool still runs any Gradle build.

### Fixed

- `time-in-test` also reports a clock reading nested in another call inside the assertion
  (`assertThat(Duration.ofNanos(System.nanoTime() - start))`, `assertTrue(expires.isAfter(Instant.now()))`)
  and one passed to a fluent AssertJ assertion (`assertThat(expires).isAfter(Instant.now().plus(ttl))`)
  ([#1](https://github.com/OneMoreLint/kotachi/issues/1), [#2](https://github.com/OneMoreLint/kotachi/issues/2)).

## [0.3.1] - 2026-12-13

### Changed

- The Gradle plugin works with the configuration cache, and says so on the Plugin Portal: the model
  tasks capture what they read from the build while it is configured and no longer touch projects
  when they run. The first build with the plugin no longer invalidates the cache entry it stores.
- The README leads with the Gradle plugin; the command-line tool's install moved under a fold.

### Fixed

- The model init script no longer calls `DomainObjectCollection.findAll(Closure)`, which Gradle 10
  removes.

## [0.3.0] - 2026-12-13

### Added

- Gradle plugin `io.github.onemorelint.kotachi`: apply it in `settings.gradle(.kts)` and run
  `./gradlew kotachiCheck`, which every `check` task also runs. It runs the kotachi release of its own
  version, downloaded once and checked by SHA-256, on the same build model as the CLI.
- `kotachi check --model <dir>` reads a build model the plugin already wrote instead of running Gradle.

## [0.2.0] - 2026-12-13

### Added

- `suppress` in each JSON finding: the ready comment `// kotachi-ignore[<rule>]: <reason>`. The SARIF help
  of every rule names it too.

### Changed

- Every rule runs by default, as in tsuka and korsai; `--profile slop` keeps the old default.

## [0.1.0] - 2026-12-13

### Added

- `kotachi check`: a deterministic whole-program linter for Kotlin/JVM Gradle builds, on the K2 Kotlin
  Analysis API. It reads the build's own model (source sets, classpaths, compiler arguments, compiler
  plugins) and analyzes every module and test source set together.
- `slop` profile (the default): `unwired-code`, `overwide-contract`, `blocking-in-async`.
- `architecture` profile (opt-in): `package-cycle`, `long-file`, `wide-directory`.
- `experimental` profile (opt-in), for rules that have not reached the default profile's bar yet
  (precision of 0.80 or more over at least 30 labeled findings on the corpus):
  `time-in-test`, `single-impl-abstraction` (interfaces and abstract classes with one implementation and
  no test double), `inert-config-field` (configuration fields and Clikt options production never reads),
  `fake-implementation` (constant bodies under a placeholder comment that production reaches) and
  `write-only-state` (properties assigned and never read).
- Text, JSON and SARIF 2.1.0 output; `--profile`, `--only`, `--ignore`, `--exclude`, `--color`,
  `--baseline`, `--write-baseline`; `kotachi.toml` configuration, where `--profile` or `--only` on the
  command line replaces the file's rule selection.
- Inline (`// kotachi-ignore[rule]: reason`) and file-wide suppressions; `@Suppress("unused")` is
  honored at every level, and a blanket suppression without a reason is reported with what it hides.
- `@Suppress("kotachi:<rule>")` on a declaration, an expression or a file, with a comment saying why. Without
  the comment it is ignored with a note, and one that silences nothing is reported as unused.
- Distribution: a platform-independent archive for JDK 17+, `install.sh`, and a Homebrew formula.
- Android modules (AGP 8 and AGP 9 built-in Kotlin): one debug variant per module with its unit and
  instrumented tests; manifest-declared classes are entry points, and names used only by other flavors
  are kept. Java-only modules of the build are read (with their annotation processors' output) so
  Kotlin code that uses them resolves, and the build's Java toolchain is the JDK analyzed against.

[unreleased]: https://github.com/OneMoreLint/kotachi/compare/v0.3.1...HEAD
[0.3.1]: https://github.com/OneMoreLint/kotachi/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/OneMoreLint/kotachi/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/OneMoreLint/kotachi/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/OneMoreLint/kotachi/releases/tag/v0.1.0
