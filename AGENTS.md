# AGENTS.md

Agent instructions for `kotachi`. See `README.md` for the rule catalog.

## Design bar

- **Whole-program only.** A `slop` check belongs here only if it needs resolved types across files,
  modules and source sets, or a closed world (the `architecture` profile adds file and directory size
  caps). Per-file style and smells belong to ktlint and detekt.
- **Precision over recall.** Every false positive on idiomatic Kotlin is a bug. A `slop` rule ships
  only at a precision of 0.80 or more over at least 30 labeled findings on the corpus; a rule that falls
  short moves to `experimental` or is removed.
- **Actionable diagnostics.** Every finding has a location, `= evidence:`, a concrete `= fix:` and a
  `= legit if:`. The rule table in `cli/.../rules/` drives `--help`, JSON, SARIF and the docs links;
  add a rule there and nowhere else.

## Repo invariants

- **Module boundary:** only `semantic/` imports the Kotlin Analysis API. `cli/` reads `ProgramFacts`.
- **Plugin and analyzer:** the Gradle plugin calls `GradleEngine` (`cli/`) in a worker process, through
  the plain-Java types of `engine-api/`, which it compiles into its own jar; the install's jars get a class
  loader that shares only that package (`KotachiWork`). Whatever crosses goes through `engine-api/`, and
  `kotachiCheck` and `kotachiFix` must keep behaving as `kotachi check` and `kotachi fix` do.
- **Fixes:** a rule marks a finding `kotachi fix` can take with an `Autofix` naming the facts to act on;
  `FixEdits.kt` turns it into text edits and `Fix.kt` keeps the edits that still compile under kotachi's
  frontend (`Extractor.diagnose`). `tests/fix/<case>/expected.txt` holds the summary and every changed file.
- **Determinism:** no `HashMap`/`HashSet`/`hashMapOf`/… in `semantic/src/main` or `cli/src/main`
  (`OrderedCollectionsTest` fails the build). A lookup-only cache may use one with a
  `// determinism: lookup only` comment on the same line. Directory listings and `System.getenv()`
  are banned by detekt's `ForbiddenMethodCall`; sort the result and suppress at the call with the
  reason. Output must be byte-identical between runs.
- **Facts format:** bump `FACTS_FORMAT_VERSION` in `Facts.kt` whenever a fact's meaning changes.
- **No partial results:** a unit that fails to analyze ends the run with exit 2 and the compiler's
  errors. Never report from what was analyzed so far.
- **Leave the analyzed project alone:** kotachi passes its Gradle init script on the command line
  and writes nothing into the project. Child processes get an explicit environment.
- **One model task:** the Gradle plugin (`gradle-plugin/`) applies the CLI's own
  `kotachi-model.init.gradle`, so a build gives the same findings either way; change the model there
  only. The plugin is compiled for Kotlin 2.2 against Gradle's own stdlib and tested on Gradle 8.14.
  The model task supports the configuration cache: `modelSpec` reads the project while the build is
  configured, `writeModel` only resolves what it captured. It supports isolated projects too: a
  project's task reads that project only, and `GradleModel.kt` joins the projects (R classes, friend
  paths, other projects' build outputs). A change to either must leave every corpus build's model
  (`KOTACHI_DUMP_MODEL`) identical, with and without `--configuration-cache`.

## Code style

ktlint formats (`ktlint -F …`, same paths as below; `brew install ktlint` gives the 2.0.0 that CI pins).
On top of it:

- A statement `if` has braced branches, even `if (done) { return }`. An `if` whose value is used
  stays on one line: `val noun = if (n == 1) "file" else "files"`. detekt enforces this with our
  own rule `IfStatementBraces` (`detekt-rules/`).
- The expression stays on the line that names it: `val rest = when {`, `val code = try {`.
- Lines are at most 120 characters, string literals and comments included (our detekt rule
  `LineLength`; ktlint skips literals). Split a long message at a phrase boundary with `+`, and
  give a long condition named parts (`val jvmStatic = …`) rather than letting ktlint wrap it.
- Blank lines split a function into steps: after a closed `if`/`for`/`when`/`try` block, before
  the final `return` of a longer function, and around local functions. No tool checks this; keep it
  when you edit.

## Verification

Before finishing a change:

```bash
ktlint "semantic/src/**/*.kt" "cli/src/**/*.kt" "detekt-rules/src/**/*.kt" "gradle-plugin/src/**/*.kt" "build-logic/src/**/*.kts" "*.kts" "*/*.kts"   # ktlint 2.0.0, as pinned in ci.yml
./gradlew build                                        # tests, allWarningsAsErrors, detekt with type resolution
./gradlew -q :cli:installDist && cli/build/install/kotachi/bin/kotachi check .   # dogfood: must print no findings
```

- Each rule has `tests/fixtures/<rule>/reported/` (a Gradle build and its `expected.txt`) and one
  `variants/<case>.edit` per guard, with `variants/<case>.expected` holding the findings the edit
  adds (`+`) or removes (`-`). A false-positive fix always adds a variant.
- `KOTACHI_BLESS=1 ./gradlew :cli:test` rewrites snapshots; read the diff before committing.
- `KOTACHI_DUMP_FACTS=<file>` writes the extracted facts as JSON, for debugging a rule;
  `KOTACHI_DUMP_MODEL=<file>` writes the build model kotachi analyzes, for comparing builds.
- Module build settings live in `build-logic/` (`kotachi.kotlin-jvm`: Java 17 target, warnings as
  errors, detekt, JUnit 5); the root `build.gradle.kts` only loads the plugins once. The build runs
  with the configuration cache on: task actions capture providers and files, never tasks or `project`.
- detekt (`config/detekt/detekt.yml`) runs as `detektMain`/`detektTest` inside `check` and fails on
  any finding. `config/detekt/baseline-*.xml` freezes complexity debt that predates detekt: never add
  to it. Fix a new finding, or suppress it at the site with `@Suppress("Rule") // why`. Its version
  in `libs.versions.toml` must analyze with the same Kotlin as ours: bump them together.
- After changing `detekt-rules/`, run `./gradlew --stop`: a running Gradle daemon keeps the old
  rule classes and silently runs them.
- detekt does not load compiler plugins, so call `decodeFromString<T>()` rather than a generated
  `T.serializer()` declared in the same module; otherwise its type resolution fails on that call.

## Corpus

`scripts/corpus/` measures precision; numbers in the README come only from there.

```bash
cd scripts/corpus
python3 run.py              # clones pinned commits into work/, runs kotachi, writes results/
python3 label-template.py   # adds new findings to labels.tsv; label each TP, FP or unsure
python3 precision.py        # results/precision.md with 95% Wilson intervals
python3 summarize.py        # results/summary.md with per-repository and per-KLOC counts
```

## Changelog

Keep a Changelog 1.1.0. Every user-visible change goes under `## [Unreleased]`. Never cut a version
section or edit `gradle.properties` by hand: the release workflow does both.

## Releases

Only through `workflow_dispatch` on `.github/workflows/release.yml` with `version=X.Y.Z` (no `v`);
`X.Y.Z-rc.N` publishes a prerelease. Never push `v*` tags by hand. Do not push to `main` while a
release runs: it aborts if `HEAD` moves.
