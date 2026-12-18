<p align="center">
  <img src="assets/banner.png" alt="kotachi (小太刀) — Short blade. Zero slop." width="900" />
</p>

<p align="center">
  <b>Whole-program Kotlin linter for the structural bloat coding agents leave behind.</b>
</p>

<p align="center">
  <a href="https://github.com/PfauLabs/kotachi/releases/latest"><img src="https://img.shields.io/github/v/release/PfauLabs/kotachi" alt="Latest release"></a>
  <a href="https://plugins.gradle.org/plugin/io.pfaulabs.kotachi"><img src="https://img.shields.io/gradle-plugin-portal/v/io.pfaulabs.kotachi" alt="Gradle plugin"></a>
  <a href="https://github.com/PfauLabs/kotachi/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/PfauLabs/kotachi/ci.yml?label=CI" alt="CI"></a>
  <a href="#getting-started"><img src="https://img.shields.io/badge/Kotlin%202.2%2B-JDK%2017%2B-2f81f7" alt="Analyzes Kotlin 2.2+, runs on JDK 17+"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="MIT license"></a>
</p>

<p align="center">
  <img src="assets/demo-check.png" width="900" alt="kotachiCheck output on adobe/ClawDEA showing blocking-in-async and write-only-state with evidence, fix, and legit if">
</p>

`kotlinc`, `ktlint`, and `detekt` look at one file at a time. Coding agents fail across files: helpers and classes nothing wires in, `String?` parameters no caller ever passes `null` to, `var` state written and never read, and `suspend` functions that block a dispatcher thread three calls down.

**kotachi** (*小太刀*) loads your Gradle build model, resolves every module and test source set together on the K2 Kotlin Analysis API, and reports what only the whole program can prove — no LLM in the loop, byte-identical output every run.

## Getting started

Add the settings plugin to `settings.gradle.kts`:

```kotlin
plugins {
    id("io.pfaulabs.kotachi") version "0.9.2"
}
```

Then run it from Gradle (it also wires into `./gradlew check`):

```bash
./gradlew kotachiCheck                      # lint the entire build (all 11 rules)
./gradlew kotachiCheck --rule-profile=slop  # only the 3 highest-precision rules
./gradlew kotachiFix --preview              # preview mechanical fixes
./gradlew kotachiFix                        # apply fixes, verified by K2
```

Runs on **JDK 17+** and analyzes **Kotlin 2.2+** JVM, Android, and Kotlin Multiplatform builds (with sibling Java modules). Tested on Gradle 8.14 and 9.9 with **Configuration Cache** and **Isolated Projects**.

<details>
<summary><b>Standalone CLI (optional — Homebrew, install script, flags)</b></summary>

The Gradle plugin is the recommended setup. To run `kotachi` outside Gradle:

```bash
brew install PfauLabs/tap/kotachi
# or: curl -LsSf https://github.com/PfauLabs/kotachi/releases/latest/download/install.sh | sh

kotachi check . --profile slop
kotachi check . --format json
kotachi check . --format sarif > kotachi.sarif
kotachi fix . --dry-run
```

Supports `--profile`, `--only`, `--ignore`, `--exclude`, `--format` (`text`, `json`, `sarif`), `--baseline`, `--write-baseline`, `--dry-run`, `--allow-dirty`, and `--color`. Exit codes: `0` clean, `1` findings, `2` compiler or config error. Uses `KOTACHI_JAVA_HOME` / `JAVA_HOME`, extra JVM flags via `KOTACHI_OPTS`, and reads `kotachi.toml` at the build root.

</details>

## Features

<img align="right" width="52%" hspace="16" src="assets/demo-fix.png" alt="kotachiFix applying mechanical fixes verified by the K2 frontend, with a git diff">

### Mechanical fixes, verified by K2

`./gradlew kotachiFix` deletes dead declarations and emptied files (`unwired-code`), tightens `T?` parameters to `T` along with needless `?.`, `!!`, and `?:` checks (`overwide-contract`), removes pure write-only `var`s (`write-only-state`), and strips unused suppressions.

Every batch is verified by kotachi's K2 frontend; any breaking edit is bisected out alone. Refuses dirty git trees unless `--allow-dirty` is passed.

<br clear="all">

### Built for coding agents and CI

Every diagnostic carries `evidence`, a concrete `fix`, `legit_if`, a ready-to-paste `suppress` comment, and a line-free `fingerprint` — so an agent repairs the code instead of muting warnings.

Install the [Pfau Labs agent plugin](https://github.com/PfauLabs/linters-agent-plugins) once for Claude Code, Codex, and Antigravity (covers `tsuka`, `korsai`, `kotachi`, and `jakiri`):

```bash
# Claude Code
claude plugin install deslop-linters --marketplace PfauLabs/linters-agent-plugins
# Codex
codex plugin marketplace add PfauLabs/linters-agent-plugins
codex plugin add deslop-linters@deslop-linters
# Antigravity
agy plugin install https://github.com/PfauLabs/linters-agent-plugins
```

Without the plugin, add one line to your `AGENTS.md` or `CLAUDE.md`:

> After Kotlin changes, run `./gradlew kotachiCheck` and fix what it reports (or add `// kotachi-ignore[<rule>]: <reason>` only when `legit if` holds).

### Honest about real Kotlin builds

- **Published libraries stay safe.** Modules publishing artifacts (`maven-publish`, plugin publishing, explicit API mode) keep their public API, while internal declarations and closed-world apps are checked in full.
- **Frameworks, Android, KMP, and codegen are understood.** Loads your build's compiler plugins (serialization, all-open/Spring, no-arg/JPA, Parcelize, Lombok), respects Android manifests, other build variants/KMP targets, Java callers, and test source sets, and never flags generated code.
- **No partial results.** If a module fails to compile, `kotachi` prints the K2 compiler errors and exits with code `2` — never reporting from an incomplete program.

## What it checks

All **11 rules** run by default. Rules graduate to the **`slop`** profile only after proving **≥ 80% precision** across **≥ 30** hand-labeled findings on real repositories.

| Rule (`slop`) | Precision | Autofix | Catches |
|---|---:|:---:|---|
| [`unwired-code`](docs/rules/unwired-code.md) | 100% | Yes | Dead declarations and clusters unreachable from any entry point (or test-only) |
| [`overwide-contract`](docs/rules/overwide-contract.md) | 97% | Yes | Nullable parameters of internal functions that no caller passes `null` to |
| [`blocking-in-async`](docs/rules/blocking-in-async.md) | 89% | — | `suspend` functions and coroutines reaching blocking I/O without `Dispatchers.IO` |

Plus **3 `architecture`** and **5 `experimental`** rules (full docs and noise guards under [`docs/rules/`](docs/rules/)):

| Group | Rules |
|---|---|
| **Architecture** | [`package-cycle`](docs/rules/package-cycle.md) · [`long-file`](docs/rules/long-file.md) · [`wide-directory`](docs/rules/wide-directory.md) |
| **Hollow layers & stubs** | [`single-impl-abstraction`](docs/rules/single-impl-abstraction.md) *(100%)* · [`fake-implementation`](docs/rules/fake-implementation.md) *(100%)* |
| **Dead state & settings** | [`write-only-state`](docs/rules/write-only-state.md) *(autofix, 100%)* · [`inert-config-field`](docs/rules/inert-config-field.md) *(100%)* |
| **Tests** | [`time-in-test`](docs/rules/time-in-test.md) *(63%)* |

## Measured on real repositories

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/corpus-signal-dark.png">
    <img src="assets/corpus-signal-light.png" width="900" alt="Corpus signal: agent-written repos average 1.04 slop findings/KLOC vs 0.47 for reference apps and 0.15 for reference libraries; precision 89%–100% for slop rules across 344 hand-labeled findings">
  </picture>
</p>

Evaluated across **21 pinned Kotlin + Gradle repositories** (**402 KLOC** of production Kotlin, **344 hand-labeled findings** in [`scripts/corpus/`](scripts/corpus/)). Reproduce with `python3 scripts/corpus/run.py`.

<details>
<summary><b>Full 21-repository corpus &amp; precision tables</b></summary>

| Repository | Kind | Prod KLOC | Slop | All | Slop/KLOC | Wall time |
|---|---|---:|---:|---:|---:|---:|
| [`sksamuel/hoplite`](https://github.com/sksamuel/hoplite) | reference-library | 9.8 | 3 | 7 | 0.31 | 21.5s |
| [`square/moshi`](https://github.com/square/moshi) | reference-library | 12.1 | 3 | 5 | 0.25 | 26.5s |
| [`square/kotlinpoet`](https://github.com/square/kotlinpoet) | reference-library | 4.4 | 1 | 4 | 0.23 | 17.0s |
| [`JetBrains/Exposed`](https://github.com/JetBrains/Exposed) | reference-library | 54.9 | 12 | 32 | 0.22 | 40.7s |
| [`pinterest/ktlint`](https://github.com/pinterest/ktlint) | reference-library | 28.2 | 2 | 9 | 0.07 | 24.8s |
| [`kora-projects/kora`](https://github.com/kora-projects/kora) | reference-library | 27.7 | 0 | 5 | 0.00 | 36.9s |
| [`spring-petclinic/spring-petclinic-kotlin`](https://github.com/spring-petclinic/spring-petclinic-kotlin) | reference-app | 1.1 | 1 | 1 | 0.91 | 6.8s |
| [`fwcd/kotlin-language-server`](https://github.com/fwcd/kotlin-language-server) | reference-app | 7.6 | 4 | 6 | 0.53 | 12.5s |
| [`facebook/ktfmt`](https://github.com/facebook/ktfmt) | reference-app | 12.4 | 6 | 9 | 0.48 | 11.4s |
| [`android/nowinandroid`](https://github.com/android/nowinandroid) | reference-app | 15.1 | 6 | 8 | 0.40 | 32.3s |
| [`inu-appcenter/ultimate-sugang-server`](https://github.com/inu-appcenter/ultimate-sugang-server) | agent | 5.7 | 22 | 24 | 3.86 | 10.1s |
| [`shubhamjaggi/gentepede-mcp`](https://github.com/shubhamjaggi/gentepede-mcp) | agent | 2.4 | 8 | 9 | 3.33 | 9.1s |
| [`DolphinsAreWeird/athena-mcp-kt`](https://github.com/DolphinsAreWeird/athena-mcp-kt) | agent | 1.3 | 4 | 6 | 3.08 | 6.7s |
| [`3x3xX3N0N/castellan`](https://github.com/3x3xX3N0N/castellan) | agent | 3.7 | 9 | 10 | 2.43 | 6.8s |
| [`adobe/ClawDEA`](https://github.com/adobe/ClawDEA) | agent | 45.6 | 98 | 120 | 2.15 | 22.2s |
| [`getdictus/dictus-android`](https://github.com/getdictus/dictus-android) | agent | 46.1 | 48 | 70 | 1.04 | 47.3s |
| [`NosFabrica/vespa-eventstore`](https://github.com/NosFabrica/vespa-eventstore) | agent | 49.3 | 27 | 61 | 0.55 | 28.9s |
| [`rawo/ktson`](https://github.com/rawo/ktson) | agent | 4.5 | 2 | 3 | 0.44 | 9.6s |
| [`androidbroadcast/Koin-Detekt`](https://github.com/androidbroadcast/Koin-Detekt) | agent | 5.2 | 2 | 2 | 0.38 | 11.6s |
| [`AieatAssam/android-network-tools`](https://github.com/AieatAssam/android-network-tools) | agent | 64.1 | 18 | 39 | 0.28 | 41.9s |
| [`lspahija/kotlin-agent-guardrails`](https://github.com/lspahija/kotlin-agent-guardrails) | agent | 0.9 | 0 | 0 | 0.00 | 6.7s |

*One additional manifest repo (`splice`) is excluded because its Gradle wrapper runs only through `bun`. Total wall time across all 21 builds: 431s on Apple M5 Pro (including Gradle model loading).*

Hand-labeled precision ([`precision.md`](scripts/corpus/results/precision.md), 95% Wilson CI):

| Rule | Profile | TP | FP | Precision | 95% CI | Repos |
|---|---|---:|---:|---:|---|---:|
| `unwired-code` | `slop` | 205 | 0 | **1.00** | `[0.98, 1.00]` | 16 |
| `overwide-contract` | `slop` | 31 | 1 | **0.97** | `[0.84, 0.99]` | 12 |
| `blocking-in-async` | `slop` | 32 | 4 | **0.89** | `[0.75, 0.96]` | 6 |
| `time-in-test` | `experimental` | 33 | 19 | **0.63** | `[0.50, 0.75]` | 7 |
| `single-impl-abstraction` | `experimental` | 8 | 0 | **1.00** | `[0.68, 1.00]` | 3 |
| `write-only-state` | `experimental` | 6 | 0 | **1.00** | `[0.61, 1.00]` | 3 |
| `inert-config-field` | `experimental` | 3 | 0 | **1.00** | `[0.44, 1.00]` | 1 |
| `fake-implementation` | `experimental` | 2 | 0 | **1.00** | `[0.34, 1.00]` | 2 |

</details>

## Configuration & suppressions

Every option is optional. Configure in `settings.gradle.kts` when you want to narrow profiles or exclude modules:

```kotlin
kotachi {
    profile = "slop"                     // slop, architecture, experimental, or all (default)
    ignore = listOf("overwide-contract")
    exclude = listOf(":samples")
    excludePaths = listOf("src/main/kotlin/legacy/**")
    disableModels = listOf("spring")     // disable specific built-in deslop-jvm-core packs
    modelsFiles = listOf("models/*.toml")
    metaAnnotations = "all"              // all (default), project, or off
    rules {
        register("package-cycle") { enabled = true }
    }
}
```

<details>
<summary><b><code>kotachi.toml</code> (for standalone CLI &amp; inline library models)</b></summary>

Used by the standalone CLI, or by the Gradle plugin when `kotachi { }` sets nothing (having both fails). Built-in framework knowledge comes from [`deslop-jvm-core`](https://github.com/PfauLabs/deslop-jvm-core)'s 42 declarative `.toml` packs and can be extended with files or inline `[models.<section>]` tables:

```toml
profile = "slop"
ignore = ["overwide-contract"]
exclude = [":samples"]
exclude_paths = ["src/main/kotlin/legacy/**"]
disable_models = ["spring"]
meta_annotations = "all"

[rules.package-cycle]
enabled = true

[models]
files = ["models/*.toml"]

[models.roots]
entry_annotations = ["com.acme.CustomEndpoint"]
member_ref_attributes = ["com.acme.Workflow#onFailure"]
```

</details>

**Suppressions** always require a reason; unused ones are flagged as notes and removed by `kotachiFix`:

```kotlin
// kotachi-ignore[unwired-code]: called by the plugin host through reflection
class LegacyHook

// kotachi-ignore-file[long-file]: cohesive protocol state table
```

`@Suppress("kotachi:<rule>")` works the same with an adjacent `// <reason>` comment (`unwired-code` also honors `@Suppress("unused")`).

**Gradual adoption & CI:** snapshot existing findings with `--write-baseline=kotachi-baseline.json` and pass `--baseline=kotachi-baseline.json` (keyed by declaration, not line number), or emit SARIF 2.1.0 with `--format=sarif --output=build/kotachi.sarif` for GitHub code scanning.

---

Part of the [Pfau Labs `#deslop` linters](https://github.com/orgs/PfauLabs/repositories?q=topic:deslop) alongside [`tsuka`](https://github.com/PfauLabs/tsuka) (TypeScript), [`korsai`](https://github.com/PfauLabs/korsai) (Rust), and [`jakiri`](https://github.com/PfauLabs/jakiri) (Java). Development invariants are in [`AGENTS.md`](AGENTS.md). Licensed under [MIT](LICENSE).
