<p align="center">
  <img src="assets/banner.png" alt="kotachi (小太刀) — Short blade. Zero slop." width="760" />
</p>

<p align="center">
  <strong>Deterministic Kotlin linter against AI slop: whole-program analysis on the K2 compiler, for coding agents and teams.</strong>
</p>

<p align="center">
  <a href="https://github.com/OneMoreLint/kotachi/releases/latest"><img src="https://img.shields.io/github/v/release/OneMoreLint/kotachi" alt="Latest release"></a>
  <a href="https://plugins.gradle.org/plugin/io.github.onemorelint.kotachi"><img src="https://img.shields.io/gradle-plugin-portal/v/io.github.onemorelint.kotachi" alt="Gradle plugin"></a>
  <a href="https://github.com/OneMoreLint/kotachi/actions/workflows/ci.yml"><img src="https://github.com/OneMoreLint/kotachi/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="#install--usage"><img src="https://img.shields.io/badge/Kotlin%202.2%2B-JDK%2017%2B-2f81f7" alt="Kotlin 2.2 or newer, JDK 17 or newer"></a>
  <a href="#using-with-coding-agents"><img src="https://img.shields.io/badge/agent%20plugin-Claude%20Code%20%7C%20Codex%20%7C%20Antigravity-8a63d2" alt="Agent plugin for Claude Code, Codex and Antigravity"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="MIT license"></a>
</p>

<p align="center">
  <a href="#install--usage">Install &amp; Usage</a> &nbsp;·&nbsp;
  <a href="#why-kotachi">Why kotachi?</a> &nbsp;·&nbsp;
  <a href="#rules">Rules (11)</a> &nbsp;·&nbsp;
  <a href="#using-with-coding-agents">Coding Agents</a> &nbsp;·&nbsp;
  <a href="#benchmarks--corpus-validation">Benchmarks</a> &nbsp;·&nbsp;
  <a href="#development">Development</a>
</p>

---

Coding agents write Kotlin that compiles, passes detekt and ktlint, and passes its tests, and still leaves
structural slop behind: helpers and classes that nothing wires in, `String?` parameters that no caller ever
passes `null` to, and `suspend` functions that block a dispatcher thread three calls down.

`kotachi` finds that slop **deterministically**. It loads your Gradle build's own model, resolves every
module and test source set together with the K2 Kotlin Analysis API, and reports what only the whole
program can show. There is no LLM in the loop, and every run gives byte-identical output. Every finding
carries the proof (`= evidence:`), the refactor (`= fix:`) and the escape hatch (`= legit if:`).

```text
error[blocking-in-async]: suspend function `Service.loadConfig` reaches blocking function `kotlin.io.readText`
  --> src/main/kotlin/demo/Service.kt:21:17
   |
21 |     suspend fun loadConfig(): String = parseConfig()
   |                 ^^^^^^^^^^
   = evidence: call chain: `Service.parseConfig` (src/main/kotlin/demo/Service.kt:21:40) -> `Service.readRaw` (src/main/kotlin/demo/Service.kt:23:41) -> `kotlin.io.readText` at src/main/kotlin/demo/Service.kt:25:62
   = evidence: no `withContext(Dispatchers.IO)`, `runInterruptible` or `flowOn` around these calls
   = fix: wrap the call to the blocking helper in `withContext(Dispatchers.IO)`, or make the helper suspend and offload inside it (wrap file and URL reads in `withContext(Dispatchers.IO)`)
   = legit if: this code only ever runs on a dispatcher meant for blocking work; then say so with `// kotachi-ignore[blocking-in-async]: <which dispatcher>`

1 finding in 1 file
```

---

## Install & Usage

> Writing code with an AI agent? Install the [OneMoreLint agent plugin](#agent-plugin) and run `/onemorelint:setup`: it sets kotachi up for you, and the agent then fixes what kotachi finds after every change.

kotachi is one archive that runs on **JDK 17 or newer** on Linux, macOS and Windows. It analyzes
Kotlin/JVM and Android Gradle builds whose Kotlin is 2.2 or newer; Java modules in the same build are
read so that Kotlin code using them resolves. Android builds need the Android SDK (`ANDROID_HOME`), as
they do for Gradle itself. In an Android module kotachi analyzes one variant, the first debug one by name.
The other flavors and build types are scanned for names, so code only they use is not reported.
A Kotlin Multiplatform module is analyzed through its Android target when it has one (`androidTarget()` or
the multiplatform Android library plugin), as the Android modules that use it see it, and through its JVM
target (`jvm()`) otherwise: the common sources and that target's, with `expect` and `actual` paired as in
the build. The other targets' sources (iOS, JS, desktop) are scanned for names the same way. A
multiplatform module with neither target is left out with `--exclude`.

### Gradle plugin (recommended)

Apply the plugin in `settings.gradle.kts`; nothing else needs installing:

```kotlin
plugins {
    id("io.github.onemorelint.kotachi") version "0.6.0"
}
```

```bash
./gradlew kotachiCheck                                   # lint the whole build
./gradlew check                                          # every `check` task runs kotachiCheck too
./gradlew kotachiCheck --only=unwired-code,blocking-in-async  # run specific rules
./gradlew kotachiCheck --ignore=overwide-contract        # skip rules
./gradlew kotachiCheck --exclude=:legacy,:samples        # leave Gradle projects out
./gradlew kotachiCheck --rule-profile=slop               # only the most precise rules
./gradlew kotachiCheck --format=sarif --output=build/kotachi.sarif  # GitHub code scanning
./gradlew kotachiCheck --write-baseline=kotachi-baseline.json       # adopt on an existing codebase
./gradlew kotachiCheck --baseline=kotachi-baseline.json             # then report only new findings
./gradlew kotachiFix                                     # make the mechanical fixes (see below)
./gradlew kotachiFix --preview                           # report them and change nothing
```

`kotachiCheck` fails the build when kotachi reports findings, and when a module does not compile: kotachi
prints the compiler's errors and never reports from a partial program. The options are the CLI's; Gradle
keeps `--profile` and `--dry-run` for itself, hence `--rule-profile` and `kotachiFix --preview`. The settings go in a `kotachi { }` block in the same
`settings.gradle.kts`; see [Configuration](#configuration).

The plugin's version is the kotachi release it runs
([latest](https://plugins.gradle.org/plugin/io.github.onemorelint.kotachi)). It downloads that release into
the Gradle user home once and checks its SHA-256. The analysis runs in a Gradle worker process on Gradle's JVM,
with a quarter of the memory as its heap; `KOTACHI_OPTS` adds JVM options, such as `-Xmx8g`. The worker stays
up between builds like the Gradle daemon, so later checks start faster. The plugin is tested on Gradle 8.14
and 9.9 with Gradle running on JDK 17 or newer, and works with the configuration cache and with isolated
projects.

<details>
<summary><strong>Command-line tool (Homebrew, install script, archive, source)</strong></summary>

```bash
# Homebrew (macOS, Linux)
brew install OneMoreLint/tap/kotachi

# Any POSIX system with curl and a JDK 17+
curl -LsSf https://github.com/OneMoreLint/kotachi/releases/latest/download/install.sh | sh
```

The installer verifies `SHA256SUMS.txt` and follows `/releases/latest` without calling the GitHub API. Pin a
version with `KOTACHI_VERSION=0.1.0` (no leading `v`), or override the default paths with
`KOTACHI_INSTALL_DIR` (`~/.local/share/kotachi`) and `KOTACHI_BIN_DIR` (`~/.local/bin`).

**Archive:** download `kotachi-<version>.tar.gz` (or `.zip` on Windows) from
[GitHub Releases](https://github.com/OneMoreLint/kotachi/releases), unpack it, and put `bin/` on your
`PATH` (`bin\kotachi.bat` on Windows). `SHA256SUMS.txt` lists the checksums.

**Which Java:** `KOTACHI_JAVA_HOME`, then `JAVA_HOME`, then `java` on the `PATH`. Extra JVM options go in
`KOTACHI_OPTS`. kotachi does not pass either variable on to the Gradle it starts.

**From source:**

```bash
git clone https://github.com/OneMoreLint/kotachi.git
cd kotachi
./gradlew :cli:installDist
cli/build/install/kotachi/bin/kotachi --version
```

Point `kotachi` at a Gradle build root (defaults to `.`):

```bash
kotachi check                                          # lint the build in the current directory
kotachi check path/to/build                            # or another one
kotachi check . --only unwired-code,blocking-in-async  # run specific rules
kotachi check . --ignore overwide-contract             # skip rules
kotachi check . --exclude :legacy,:samples             # leave Gradle projects out
kotachi check . --profile slop                         # only the most precise rules
kotachi check . --format json                          # structured output for CI and agents
kotachi check . --format sarif > kotachi.sarif         # GitHub code scanning
kotachi check . --write-baseline kotachi-baseline.json # adopt on an existing codebase
kotachi check . --baseline kotachi-baseline.json       # then report only new findings
kotachi fix                                            # make the mechanical fixes (see below)
kotachi fix --only unwired-code --dry-run              # report them and change nothing
```

`kotachi` exits with **`0`** when clean, **`1`** when it reports findings, and **`2`** when the tool or
the build fails, ready for CI and agent loops. If a module does not compile, kotachi prints the compiler's
errors and exits 2: it never reports from a partial program. The command-line tool reads its settings from
`kotachi.toml` at the build root; see [Configuration](#configuration).

</details>

### Let kotachi make the mechanical fixes

`kotachi fix` (`./gradlew kotachiFix` with the plugin) runs the selected rules, with the same `--only`,
`--ignore`, `--profile`, `--exclude`, `--baseline` and settings as `check`, and makes the changes their
findings ask for where the change is mechanical:

- `unwired-code`: the dead declarations go, with their KDoc, annotations and the `//` comment lines right above
  them (`// region` markers stay), the imports of them, the overrides of a dead interface member, and a file
  left with no code. A finding only tests reach stays: it needs a person to move it.
- `overwide-contract`: `name: T? = null` becomes `name: T`, and the null handling the new type makes needless
  goes with it: `x?.f()` becomes `x.f()`, `x!!` becomes `x`, `x ?: fallback` becomes `x`, and
  `if (x == null) ...` without an `else` is deleted.
- `write-only-state`: the property and every assignment to it go, when each assigned value and the initializer
  are a constant or a name (`= 0`, `= Mode.IDLE`, `x++`), so deleting them deletes nothing that runs.
- Unused suppressions: a `kotachi-ignore` comment, or a `kotachi:` id in `@Suppress`, that silences nothing
  goes, when every rule it names ran.

Then it compiles the result with kotachi's frontend, the one `check` uses. A change that breaks the build goes
back, alone: kotachi bisects the changes until the rest compile. A `when` branch or a null check it cannot
remove (`null ->`, `x != null`) counts as breaking the build, since a build with warnings as errors would
fail. It ends with what it fixed, what it left as it was and why, and the findings left for a person. On
an IntelliJ plugin of about 700 Kotlin files:

```text
kotachi: fixed 38 findings in 31 files
      6  overwide-contract
     31  unwired-code
      1  write-only-state
kotachi: removed 1 null check the non-null types made needless (`?.` to `.`, `!!`, `?: …`)
kotachi: 87 findings left that kotachi could not fix by itself; `kotachi check` lists them
     14  blocking-in-async
     53  unwired-code
     ...
```

A change it backs out is listed with the compiler error it caused:

```text
kotachi: left 1 fixable finding as it was: the fix breaks the build
  src/main/kotlin/demo/Main.kt:29:11: overwide-contract: `value` of `widen` admits `null`, but no call passes it
      src/main/kotlin/demo/Main.kt:31:12: Null cannot be a value of a non-null type 'String'.
```

It refuses a work tree git does not track or that has uncommitted changes, so that the fixes can be reviewed
and undone with git; `--allow-dirty` fixes one anyway. `--dry-run` (`--preview` for the plugin) reports the
same and puts every file back. Files keep their line ends. `check` says how many findings `fix` can take, and
`--format json` marks each finding `"fixable"`. `kotachi fix` exits like `check`: `0` when nothing is left,
`1` when findings are, `2` on errors; `kotachiFix` fails the build only on errors.

---

## Why *kotachi*?

A **kotachi** (*小太刀*) is a short sword: a blade cut down to what close work needs. It is the Kotlin
sibling of [`tsuka`](https://github.com/OneMoreLint/tsuka) (TypeScript) and
[`korsai`](https://github.com/OneMoreLint/korsai) (Rust) in the
[`OneMoreLint`](https://github.com/OneMoreLint) family. That is what kotachi asks of code: no part that does
not do something. Agents grow code the other way:

- a new helper next to the old one, with the old one never deleted,
- nullable parameters "to be safe" that every caller passes non-null,
- `suspend` on a function whose body still blocks,
- a class written for a plan that changed, compiling and tested, and called by nothing.

None of this shows in one file. A per-file linter cannot know that nothing calls a function, that every
caller passes a value, or that a call three frames down blocks. kotachi sees the whole build at once.

### How it fits your stack

| Tool | What it owns |
|---|---|
| **Kotlin compiler** | Types, nullability, warnings (`allWarningsAsErrors`), unused locals and parameters |
| **ktlint** | Formatting and code style |
| **detekt** | Per-file smells, complexity, naming, style and potential bugs |
| **kotachi** | Whole-program findings: unreachable code across modules, contracts wider than every call, blocking reached from coroutines, hollow abstractions, settings and state nothing reads, placeholder implementations |

In `slop`, if a check can be written per file, kotachi leaves it to the compiler, ktlint or detekt.

### Core guarantees

- **Deterministic.** Ordered collections only (enforced by a test), a total order on findings, and a test
  that runs the analysis twice and compares the facts byte for byte.
- **The build's truth.** kotachi asks Gradle for each source set's sources, classpath, compiler arguments,
  opt-ins and compiler plugins (serialization, all-open/Spring, no-arg/JPA, sam-with-receiver,
  assignment, Lombok, Parcelize), and analyzes with the language version the build uses.
- **Closed world, honestly.** Published modules (`maven-publish`, plugin publishing, explicit API mode)
  keep their public API. Names used from Java, resources or strings, and framework annotations, count as
  uses.
- **Tests count.** Test source sets and test-support modules are part of the program: a test that passes
  `null` keeps a parameter nullable, and code used only by tests is reported as such.
- **Agent-ready diagnostics.** Every finding has a location, evidence, a fix and a `legit if`.

---

## Rules

Every rule belongs to a profile, and all of them run by default. `--profile slop` runs only the most
precise rules; `architecture` and `experimental` hold the disputable ones and the ones still being tuned.

### `slop` (`--profile slop`)

| Category | Rule | What it catches |
|---|---|---|
| **Dead code** | [`unwired-code`](docs/rules/unwired-code.md) | Production declarations no entry point reaches, one finding per dead cluster, or reached only from tests (`only from tests (n references)`). |
| **Overwide interfaces** | [`overwide-contract`](docs/rules/overwide-contract.md) | Nullable parameters of internal functions that no call, tests included, passes `null` or a nullable value to. |
| **Async safety** | [`blocking-in-async`](docs/rules/blocking-in-async.md) | Suspend functions and coroutine bodies that reach a blocking JDK or library call, directly or up to four plain calls down, without `withContext(Dispatchers.IO)`. |

### `architecture` (`--profile architecture`)

| Rule | What it catches |
|---|---|
| [`package-cycle`](docs/rules/package-cycle.md) | Packages of one source set that use each other's declarations in a cycle. |
| [`long-file`](docs/rules/long-file.md) | Production files with more than 800 lines of code. |
| [`wide-directory`](docs/rules/wide-directory.md) | Directories with more than 30 production Kotlin files directly inside; directories of modules never count. |

### `experimental` (`--profile experimental`)

Rules that have not passed the bar for `slop` yet: precision of at least 0.80 over at least
30 labeled findings.

| Rule | What it catches |
|---|---|
| [`single-impl-abstraction`](docs/rules/single-impl-abstraction.md) | Interfaces and abstract classes with one implementation in their own module and no test double. |
| [`inert-config-field`](docs/rules/inert-config-field.md) | Fields of configuration classes (`@ConfigurationProperties`, `*Config`, `*Settings`, …) and Clikt options that production loads but never reads. |
| [`fake-implementation`](docs/rules/fake-implementation.md) | Functions production reaches that only return a constant (or do nothing) under a comment that calls them a placeholder ("in a real implementation", "for now", `TODO`). |
| [`write-only-state`](docs/rules/write-only-state.md) | Mutable properties the code assigns but nothing, tests included, ever reads. |
| [`time-in-test`](docs/rules/time-in-test.md) | Unit tests that sleep for real and then assert, or assert on a wall-clock reading or measured duration. Tests that wait for a database or file-system clock to tick look the same to it. |


<details>
<summary><strong>When rules stay silent (built-in noise guards)</strong></summary>

Each guard has a fixture variant under `tests/fixtures/<rule>/variants/`, except the Android ones (manifest
classes, other variants), which the corpus checks on nowinandroid: the fixtures run without the Android SDK.

- **Everywhere:** generated code (generated source roots, `@generated`, `DO NOT EDIT`) is never reported;
  references from it count as uses.
- **`unwired-code`:** roots are `main`, the `application` main class, published public API, framework
  annotations (`@PostConstruct` and `@PreDestroy` included), classes named in Android manifests, names in
  Java sources and in the variants not analyzed, resources and string literals, `expect`/`actual`/`external`.
  A live member keeps its class alive, not the other way round; a live class keeps its enum entries, companion,
  constructor properties, operators, overrides of live or library members, and self-registering DSL
  properties (`val byName = index(...)`). `@VisibleForTesting` code is not "only from tests". Modules named
  for tests or used only by tests are test support.
- **`overwide-contract`:** silent if any call passes `null` or a nullable value (platform types and
  unbounded type parameters count), leaves out a default that may be `null`, or uses the function as a
  value; for open, abstract, override, interface, `expect`/`actual`/`external`, operator and framework
  functions, names used from Java, and published API.
- **`blocking-in-async`:** silent under `withContext`/`launch`/`async` with a dispatcher other than
  `Main`/`Unconfined` (`NonCancellable + Dispatchers.IO` and an injected `ioDispatcher` count),
  `runInterruptible`, or `flowOn(...)`; when every production caller offloads; in `runBlocking`, threads
  and callbacks, and in suspend lambdas kept in a property or a default value; never calls a non-suspend
  function async.
- **`single-impl-abstraction`:** silent when tests implement or mock it (`mockk`, Mockito, `@MockK`), when
  the only implementation is an object expression or is itself open or abstract, when the implementation
  lives in another Gradle project, and for `fun interface`, `sealed`, framework-annotated and published types.
- **`inert-config-field`:** silent for derived, delegated, `@Transient` and `@JsonIgnore` fields, for
  classes production never reaches, for classes handed to `external` (JNI) functions, and for fields named
  in Java sources; a named argument that passes a value in is not a read.
- **`fake-implementation`:** silent without a placeholder comment, when a comment says the constant is
  intended ("no-op", "intentionally", "by design"), for open and abstract members, interface defaults,
  class comments that only describe data ("events carry a fake signature"),
  `actual`/`expect`, Compose previews, and classes named `Fake*`, `Noop*`, `InMemory*` and the like.
- **`write-only-state`:** silent for custom setters and getters, delegates, overrides and interface
  properties, constructor
  properties of data classes, framework-annotated classes, and names used from Java; an increment whose
  result is used is a read.
- **`time-in-test`:** silent for `delay` under `runTest` (virtual time), clocks passed explicitly
  (`Instant.now(clock)`), clock reads outside assertions, sleeps that pace a polling loop (`while`, a `for`
  that breaks, a `repeat` that returns), sleeps in concurrent workers (`Thread { }` included) or in fakes
  handed to the code under test, tests without assertions, and integration,
  e2e, performance and similar suites.

</details>

---

## Configuration

With the Gradle plugin, the settings go in a `kotachi { }` block in `settings.gradle.kts`, after `plugins { }`:

```kotlin
kotachi {
    profile = "slop"                     // slop, architecture, experimental or all (the default)
    // only = listOf("unwired-code", "blocking-in-async")
    ignore = listOf("overwide-contract")
    exclude = listOf(":samples")
    excludePaths = listOf("src/main/kotlin/legacy/**")
    rules {
        register("package-cycle") { enabled = true }
    }
}
```

Every setting is optional. Unknown profiles and rules and invalid globs fail `kotachiCheck`. Its options
override the block: `--only` or `--rule-profile` replaces the block's selection (`rules` included, and `--only`
drops its `ignore`), and `--ignore` replaces its `ignore`.

The command-line tool reads the same settings from `kotachi.toml` at the build root, with `exclude_paths` for
`excludePaths` and a `[rules.<rule>]` table for each rule. Its flags override the file as `kotachiCheck`
options override the block. Unknown keys are errors too.

```toml
profile = "slop"
ignore = ["overwide-contract"]
exclude = [":samples"]
exclude_paths = ["src/main/kotlin/legacy/**"]

[rules.package-cycle]
enabled = true
```

The plugin reads `kotachi.toml` as well when its block sets nothing. A build with both fails, so the settings
are never split between two places.

**Suppressions** need a reason; one without a reason, or one that suppresses nothing, is reported as a note.
Place the comment on the line above the declaration (annotations in between are fine) or as a trailing
comment on the reported line:

```kotlin
// kotachi-ignore[unwired-code]: called by the plugin host through reflection
class LegacyHook
```

`// kotachi-ignore-file[<rule>]: <reason>` covers a whole file.

`@Suppress("kotachi:<rule>")` does the same as an annotation. It covers the declaration, expression or file it
is written on, and the reason goes in a comment on the line above it or after it on the same line:

```kotlin
// Called once at startup, before the dispatcher serves requests.
@Suppress("kotachi:blocking-in-async")
suspend fun warmUp() { Thread.sleep(100) }
```

A finding is silenced when its reported position falls inside what the annotation covers: on a `suspend`
function `blocking-in-async` reports at the function declaration, and on a `launch`/`async`/`flow` coroutine
body it reports at the call inside the lambda.
`unwired-code` also honors `@Suppress("unused")` and the like at every level (declaration, class, file).

## CLI Reference

```text
usage: kotachi check [<options>] [<path>]
       kotachi fix [--dry-run] [--allow-dirty] [<options>] [<path>]
       kotachi --help | --version
```

| Flag | Values | Default | Notes |
|---|---|---|---|
| `--format` | `text`, `json`, `sarif` | `text` | `json` has a schema version, counts, a ready `suppress` comment and docs links; `sarif` is SARIF 2.1.0 for GitHub code scanning |
| `--profile` | `slop`, `architecture`, `experimental`, `all` | `all` | Which rules run |
| `--only` / `--ignore` | comma-separated rules | none | Run exactly these rules / skip these rules |
| `--exclude` | comma-separated Gradle paths | none | Leave projects out; the public API of the modules they depend on then counts as used |
| `--color` | `auto`, `always`, `never` | `auto` | `auto` colors only a TTY and respects [`NO_COLOR`](https://no-color.org/) |
| `--baseline` | file | none | Hide findings recorded in the baseline (by rule and declaration, not by line) |
| `--write-baseline` | file | none | Record current findings, sorted, and exit 0 |
| `--dry-run` | | | `fix` only: report what it would fix and put every file back |
| `--allow-dirty` | | | `fix` only: fix a work tree with uncommitted changes, or one git does not track |

---

## Using with coding agents

kotachi sits in the agent's loop next to the compiler and the tests. Piped output drops ANSI colors and
keeps the snippets; `--format json` gives structured findings. Because each finding says why, how to fix it
and when it is fine, agents fix the code instead of suppressing.

### Agent plugin

If agents write your code, install the [OneMoreLint agent plugin](https://github.com/OneMoreLint/agent-plugins) next to kotachi. It works in Claude Code, Codex and Antigravity, and one install covers tsuka, korsai and kotachi:

```bash
# Claude Code
claude plugin install onemorelint --marketplace OneMoreLint/agent-plugins
# Codex
codex plugin marketplace add OneMoreLint/agent-plugins && codex plugin add onemorelint@onemorelint
# Antigravity
agy plugin install https://github.com/OneMoreLint/agent-plugins
```

- `/onemorelint:setup` adds the kotachi Gradle plugin to `settings.gradle.kts` once you agree, or else installs the command-line tool with Homebrew or the installer, and runs kotachi once. Run it again later to update.
- After the agent changes Kotlin code, the plugin's `lint` skill runs kotachi, makes the change that each finding's `fix` names, and suppresses a finding only when its `legit_if` holds, with a reason. When it cannot tell, it asks you. When a finding is wrong, it says why in the suppression and offers to report the false positive. It never moves findings into a baseline or turns rules off in the settings unless you ask.

Antigravity uses the same `/onemorelint:setup` and `/onemorelint:lint`. In Codex, type `$` instead of `/`: `$onemorelint:setup`, `$onemorelint:lint`.

### Without the plugin

Add this line to your `AGENTS.md` or `CLAUDE.md`:

```markdown
After Kotlin changes, run `./gradlew kotachiCheck` and fix what it reports (or add `// kotachi-ignore[<rule>]: <reason>` when its `legit if` applies).
```

- **JSON in the loop.** `--format json` emits structured findings with schema version, locations, evidence,
  fixes, a ready `suppress` comment and docs links, and exit code `1` signals work left to do.
- **Suppressions need a reason.** A bare `kotachi-ignore` without a reason is ignored and reported as a note,
  so agents cannot silently mute findings; reviewers can grep `kotachi-ignore` to audit every exception.
- **Baselines for existing code.** Commit a baseline (`--write-baseline`) keyed by rule and declaration (not
  line numbers) so agents are held to zero new findings from day one.

---

## Benchmarks & Corpus Validation

Numbers below come from `scripts/corpus/` (pinned commits in `manifest.tsv`; findings labeled by hand in
`labels.tsv`). Anything not in that harness is not claimed here.

**Corpus:** 22 Gradle builds at pinned commits: 6 reference libraries (moshi, kotlinpoet, Exposed,
ktlint, hoplite, kora), 4 reference applications (spring-petclinic-kotlin, kotlin-language-server, ktfmt,
nowinandroid) and 12 builds written by coding agents, two of them Android apps (dictus-android,
network-tools). kora mixes Java and Kotlin modules. 21 were analyzed: about 400 KLOC of production Kotlin
and 420 KLOC of tests, without the modules the manifest excludes. One agent build (splice) is not
analyzed: its Gradle wrapper only runs through bun.

**Precision by rule** (every finding labeled by hand; 95% Wilson score interval):

| Rule | TP | FP | Precision | 95% interval |
|---|---:|---:|---:|---|
| `unwired-code` | 205 | 0 | 1.00 | [0.98, 1.00] |
| `overwide-contract` | 31 | 1 | 0.97 | [0.84, 0.99] |
| `blocking-in-async` | 32 | 4 | 0.89 | [0.75, 0.96] |
| `time-in-test` (experimental) | 33 | 19 | 0.63 | [0.50, 0.75] |
| `single-impl-abstraction` (experimental) | 8 | 0 | 1.00 | [0.68, 1.00] |
| `write-only-state` (experimental) | 6 | 0 | 1.00 | [0.61, 1.00] |
| `inert-config-field` (experimental) | 3 | 0 | 1.00 | [0.44, 1.00] |
| `fake-implementation` (experimental) | 2 | 0 | 1.00 | [0.34, 1.00] |

The labels are the author's, and false positives found on this corpus were fixed before these numbers
were taken (each fix has a fixture variant; `labels-retired.tsv` keeps them). The four `blocking-in-async`
false positives are suspend helpers of sequential benchmark probes in `runBlocking`, where blocking
stalls nothing; three more from the same module are labeled unsure and left out. A rule enters `slop` at a
precision of 0.80 or more over at least 30 labeled findings; the intervals show how much a small sample
can mislead. The four newest rules have fewer than 30 findings each, so they stay in `experimental`.
Architecture rules are not labeled: whether a long file or a package cycle is a problem is a judgement
call.

**Signal:** `slop` findings per KLOC of production Kotlin.

| Builds | KLOC | `unwired-code` | `overwide-contract` | `blocking-in-async` |
|---|---:|---:|---:|---:|
| agent-written | 228.8 | 0.83 | 0.05 | 0.17 |
| reference applications | 36.2 | 0.22 | 0.25 | 0.00 |
| reference libraries | 137.1 | 0.06 | 0.09 | 0.01 |

**Speed:** 432 s for all 21 builds on an Apple M5 Pro, wall clock, including Gradle's model build;
41 s for Exposed (55 KLOC production, 84 KLOC tests, 27 Gradle projects), 32 s for nowinandroid. There is
no cache yet: every run analyzes the whole build.

Reproduce with `scripts/corpus/run.py`, `label-template.py` and `precision.py`; see [`AGENTS.md`](AGENTS.md).

---

## Development

Three Gradle modules:

- `semantic/`: the only module that imports the Kotlin Analysis API. Builds a standalone K2 session per
  source set from the Gradle model and extracts versioned, ordered `ProgramFacts`.
- `cli/`: parses the command line with [Clikt](https://ajalt.github.io/clikt/), reads the Gradle model
  through an init script passed on the command line, indexes the facts, runs the rules and renders text,
  JSON and SARIF.
- `detekt-rules/`: kotachi's own detekt rules for its code style; used by the build only, never shipped.

Every rule has a fixture build under `tests/fixtures/<rule>/reported/` and `variants/*.edit` files that
prove each guard:

```bash
./gradlew build                    # tests and detekt, with warnings as errors
KOTACHI_BLESS=1 ./gradlew :cli:test  # refresh snapshots after an intended output change
```

See [`AGENTS.md`](AGENTS.md) for the rest.

## License

[MIT](LICENSE)
