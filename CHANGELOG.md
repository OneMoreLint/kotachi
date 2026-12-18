# Changelog

All notable changes to `kotachi` are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Changed

- Upgraded `io.pfaulabs:deslop-jvm-core` to `0.1.5` and resolved it directly from Maven Central (removing the custom GitHub Pages Maven repository).

## [0.9.2] - 2026-12-18

### Changed

- Upgraded `io.pfaulabs:deslop-jvm-core` to `0.1.4` (hardened TOML/bytecode/resource scanners and JSpecify
  `@NullMarked` API nullability).

### Fixed

- `kotachi fix`: always restore modified files on disk when every candidate fix fails compilation, and replace
  the empty-file regex with a Kotlin header scanner so code after `package`/`@file:` annotations or nested
  block comments is never deleted.
- `kotachiCheck`: reject invalid `--format` values with exit code 2 (matching `kotachi check`), avoid
  invalidating the Gradle configuration cache on unrelated `kotachi.toml` edits, close replaced `URLClassLoader`
  instances in the worker daemon, add HTTP download timeouts, clamp worker heap sizing, and fall back cleanly
  when filesystems disallow `ATOMIC_MOVE`.
- `semantic`: scope annotation/supertype caches per unit to avoid cross-module classpath poisoning, prevent
  `expect` declarations from overwriting `actual` supertypes/overrides, fix `Ref.compareTo` total ordering,
  guard Android variants without a `*Debug` variant in the Gradle init script, and use UTF-8 consistently
  across child processes and model JSON I/O.
- `rules`: keep `unwired-code` reachability roots immutable across analysis passes, cache `productionLive`
  once per `Program`, fix package-less callee handling and `delay` matching in `time-in-test`, and preserve
  multi-module duplicate-FQCN config interfaces in `inert-config-field`.

## [0.9.1] - 2026-12-17

### Fixed

- `inert-config-field`: exclude database entity classes annotated with `[boilerplate] entity_annotations`
  (such as `@Entity`, `@EntityJdbc`, `@Table`) from name-based `*Settings`/`*Config` heuristics.
- `single-impl-abstraction`: skip empty marker interfaces (no members, no supertypes) and abstractions whose
  sole implementation is already unreachable in production (`unwired-code`).
- `unwired-code`:
  - DI-instantiated types (`instantiated_annotations`) and generated adapters/proxies no longer keep unused
    overrides of dead project interfaces alive; overrides stay live only when the overridden declaration is
    live or external.
  - Generated subtypes (e.g. KSP/APT proxies, repository implementations, mappers) now come alive with their
    project supertypes instead of acting as unconditional roots that mask dead annotated types.
  - Upgraded `deslop-jvm-core` to `0.1.3` with tighter Kora model classifications (`Component`/`Module` as
    `instantiated_annotations`, `AopAnnotation`/`Cacheable`/`Retry` as `proxy_type_annotations`, and removing
    non-root entity/serializer/`@Query` entries).

## [0.9.0] - 2026-12-17

### Added

- Declarative JVM/Kotlin library models powered by `io.pfaulabs:deslop-jvm-core` (42 built-in `.toml` packs),
  configurable in `kotachi.toml` (`disable_models`, `meta_annotations = "all" | "project" | "off"`,
  `[models] files = [...]` with glob support, and inline `[models.<section>]` overrides) and in the
  `kotachi { }` Gradle settings DSL (`disableModels`, `modelsFiles`, `metaAnnotations`).
- Split `entry_annotations` vs `instantiated_annotations` rooting so DI-constructed beans (`@Component`,
  `@Service`, `@Repository`, `@Singleton`, Koin `@Single`/`@Factory`) keep the type and its interface overrides
  live while checking unused public helpers.
- Declarative `proxy_type_annotations` support (with inheritance and meta-annotations) protecting proxied
  abstractions (`@Transactional`, `@Async`, `@Retryable`, `@PreAuthorize`, `@Validated`) in
  `single-impl-abstraction` and excluding them from custom-annotation hints.
- Annotation attribute reference resolution (`member_ref_attributes` for Resilience4j `fallbackMethod`, Spring
  `@Bean(initMethod/destroyMethod)`, JUnit `@MethodSource`, and SpEL `expr_ref_attributes` for `@bean.member`,
  `#root.target.*`, and `T(pkg.Type).*`).
- Actionable `= legit if:` hints in `unwired-code` and `write-only-state` naming unmodeled custom annotations
  with the exact `[models.roots]` key to configure (excluding inert, telemetry, validation, and proxy annotations).
- Shared `ExternalResourceScanner`, `GraphqlSchemaScanner`, and `BytecodeRefScanner` integration for
  `META-INF/services`, `spring.factories`, `AutoConfiguration.imports`, `plugin.yml`/`paper-plugin.yml`,
  GraphQL schemas (`*.graphqls`), and exact compiled Java/Groovy/Scala sibling bytecode references.

### Changed

- Removed hardcoded library/framework lists across `Program`, `UnwiredRoots`, `WriteOnlyState`,
  `InertConfigField`, `BlockingInAsync`, `TimeInTest`, and `SingleImplAbstraction` in favor of declarative
  `LibraryModels` and `SemanticModels` (`FACTS_FORMAT_VERSION` bumped to 15; `SemanticModels.fingerprint()`
  folded into the per-unit cache key).

## [0.8.1] - 2026-12-17

### Changed

- Republished the Gradle plugin (`io.pfaulabs.kotachi`) to the Gradle Plugin Portal after `pfaulabs.io`
  domain verification.

## [0.8.0] - 2026-12-16

### Changed

- Substantially sped up analysis, model loading, and `kotachi fix` without changing diagnostics or determinism:
  - Partitioned classpath JARs into exact `(jvmTarget, usingUnits)` equivalence classes so shared dependencies
    are indexed once per session instead of once per source set.
  - Added a content-addressed per-unit incremental facts cache under `~/.cache/kotachi/units` (outside the
    analyzed project; override with `KOTACHI_CACHE_DIR` or disable with `KOTACHI_NO_CACHE=1`) that skips
    re-analyzing unchanged source sets and bypasses the K2 session on full cache hits.
  - Scoped `kotachi fix` verification to edited source sets and their transitive dependents.
  - Kept the CLI's Gradle init script and model output under `~/.cache/kotachi` so builds with Gradle's
    configuration cache and isolated projects reuse cached configuration; removed `:kotachiCleanModel`
    serialization, emitted compact model JSON, skipped unused variant artifact resolution when no modules are
    excluded, and read JDK versions from `release` in the CLI launcher.
  - Reduced redundant semantic pass work: skipped `KtCallExpression` invoke-reference resolution on direct
    function/constructor calls, gated `CallArguments` on targets with nullable parameters or receivers, filtered
    reference resolution to referenceable PSI types, eliminated redundant file walks, consumer-gated `Ref`
    metadata (`FACTS_FORMAT_VERSION` bumped to 14), and switched Java identifier scanning to a single-pass
    character scanner.

## [0.7.1] - 2026-12-16

### Changed

- Updated repository, Homebrew tap, SARIF/docs, and Gradle Plugin Portal metadata URLs (`website` and `vcsUrl`) to `https://github.com/PfauLabs/kotachi`.

## [0.7.0] - 2026-12-16

### Changed

- Renamed the Kotlin/Java packages, Maven group, and Gradle plugin ID from `io.github.onemorelint.kotachi` to `io.pfaulabs.kotachi`.

## [0.6.0] - 2026-12-15

### Added

- The Gradle plugin takes its settings from a `kotachi { }` block in `settings.gradle(.kts)`: `profile`,
  `only`, `ignore`, `exclude`, `excludePaths` and `rules { register("<rule>") { enabled = … } }`, the keys of
  `kotachi.toml`. `kotachiCheck` options override the block as the CLI's flags override the file. The plugin
  still reads `kotachi.toml` when the block sets nothing; a build that has both fails.
- `kotachi fix` and the plugin's `kotachiFix` task make the mechanical changes findings ask for: they delete
  dead clusters (`unwired-code`) with their comments, imports and overrides; make overwide parameters
  non-null (`overwide-contract`) and remove the `?.`, `!!`, `?:` and `if (x == null)` guards the new type
  makes needless; delete write-only properties whose assignments have no effects (`write-only-state`); and
  remove unused suppressions. The result is compiled with kotachi's frontend, and changes that break it are
  bisected out and listed. `fix` refuses a work tree with uncommitted changes unless `--allow-dirty`, and
  `--dry-run` (`--preview` for the task) puts every file back. `check` says how many findings `fix` can take,
  and each finding in `--format json` has `fixable`.

### Changed

- The Gradle plugin no longer runs the `kotachi` command: `kotachiCheck` calls the analyzer of the same
  release in a Gradle worker process, which stays up between builds, so a later check skips the JVM start
  and the analyzer's warm-up. The worker's heap is a quarter of the memory, as the CLI's JVM takes by
  default, and `KOTACHI_OPTS` adds JVM options as it does for the CLI. The CLI's undocumented `--model`
  option, which only the plugin used, is gone.

## [0.5.0] - 2026-12-14

### Added

- Kotlin Multiplatform modules with an Android or JVM target: kotachi analyzes the common sources with
  those of the Android target (`androidTarget()` or `com.android.kotlin.multiplatform.library`), or else
  of the JVM target, pairs `expect` with `actual` across intermediate source sets, and scans the other
  targets' sources for names, so code only iOS or JS uses is not reported. An `expect` that nothing
  uses is reported with its `actual`. Before, any multiplatform module had to be left out with `--exclude`.

### Fixed

- `blocking-in-async` finds blocking calls in a local function (`suspend fun read() = file.readText()`
  inside another function) and in an array initializer (`LongArray(n) { … }`), which run in place.
- `unwired-code` no longer keeps a declaration alive for `@Composable`, `@Stable` or another annotation of
  Compose's runtime, for `@SuppressLint`, or for an opt-in or DSL marker (`@ExperimentalMaterial3Api`):
  none of them makes anything call the declaration. A dead composable is reported now; `@Preview` still
  keeps one alive.
- `unwired-code` with `--exclude`: only the public API of the modules an excluded module depends on
  counts as used. Before, excluding any module, even a vendored library that uses nothing of the
  project, kept the public API of every module alive.
- `unwired-code` reports dead classes in Dagger, Hilt and Guice modules: `@Inject`, `@Singleton`,
  `@HiltViewModel` and `@AndroidEntryPoint` no longer keep a class alive there, nor do the factories
  Dagger generates for every injectable class. A class is alive when an injection site names it.
- `unwired-code` again keeps constructor properties alive in modules with Jackson, Gson, Moshi or
  Firebase on the classpath: 0.4.0 never recognized those libraries.
- `unwired-code` counts the imports of source code held in a string, which an annotation processor's
  test compiles, as uses: the annotations such a test applies are not reported.

## [0.4.0] - 2026-12-13

### Changed

- The Gradle plugin works with isolated projects, and says so on the Plugin Portal: each project's model
  task reads only that project, and kotachi joins the projects' models itself. The plugin now needs
  Gradle 8.8 or newer; the command-line tool still runs any Gradle build.
- `overwide-contract` also checks a nullable extension receiver and the constructor parameters of a
  final class with one constructor, and treats a parameter passed on unchanged from another overwide one
  as non-null, so the function that holds the dead null handling is reported with its wrappers
  ([#6](https://github.com/OneMoreLint/kotachi/issues/6), [#7](https://github.com/OneMoreLint/kotachi/issues/7), [#8](https://github.com/OneMoreLint/kotachi/issues/8)).
- `blocking-in-async` follows a call to an interface or abstract member into its implementation when
  production has exactly one, and knows Bukkit's `YamlConfiguration` file reads and writes ([#3](https://github.com/OneMoreLint/kotachi/issues/3), [#4](https://github.com/OneMoreLint/kotachi/issues/4)).
- `inert-config-field` checks Kora configuration interfaces (`@ConfigSource`, `@ConfigMapper`) ([#9](https://github.com/OneMoreLint/kotachi/issues/9)).
- `unwired-code` reports an unread constructor property of a plain class like a body property, where no
  data-class machinery, framework or reflective serializer can read it ([#16](https://github.com/OneMoreLint/kotachi/issues/16)).

### Fixed

- `blocking-in-async` reads the dispatcher a call moves to from its value, followed through `val`s, not
  from its name: `Dispatchers.Default` no longer counts as an offload under any name, and a dedicated
  pool (`executor.asCoroutineDispatcher()`) does under any name ([#5](https://github.com/OneMoreLint/kotachi/issues/5), [#17](https://github.com/OneMoreLint/kotachi/issues/17)).
- `unwired-code` no longer keeps a class alive for a framework annotation on one of its members when
  nothing creates or registers the class, for a codec annotation (`@Serializable`, `@Json`) or a generated
  codec when nothing else names it, for an annotation the project declares that nothing reads, or for
  names in Java comments and protocol buffer stubs ([#11](https://github.com/OneMoreLint/kotachi/issues/11), [#12](https://github.com/OneMoreLint/kotachi/issues/12), [#13](https://github.com/OneMoreLint/kotachi/issues/13), [#14](https://github.com/OneMoreLint/kotachi/issues/14)).
- `write-only-state` reports an increment that ends a lambda whose result is thrown away
  (`synchronized(lock) { hits++ }`), and in a class with a dependency injector's annotation
  (`@Component`) or an annotation the project declares that nothing reads ([#10](https://github.com/OneMoreLint/kotachi/issues/10), [#14](https://github.com/OneMoreLint/kotachi/issues/14), [#15](https://github.com/OneMoreLint/kotachi/issues/15)).
- `long-file` no longer counts KDoc lines as code ([#18](https://github.com/OneMoreLint/kotachi/issues/18)).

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

[unreleased]: https://github.com/OneMoreLint/kotachi/compare/v0.9.2...HEAD
[0.9.2]: https://github.com/OneMoreLint/kotachi/compare/v0.9.1...v0.9.2
[0.9.1]: https://github.com/OneMoreLint/kotachi/compare/v0.9.0...v0.9.1
[0.9.0]: https://github.com/OneMoreLint/kotachi/compare/v0.8.1...v0.9.0
[0.8.1]: https://github.com/OneMoreLint/kotachi/compare/v0.8.0...v0.8.1
[0.8.0]: https://github.com/OneMoreLint/kotachi/compare/v0.7.1...v0.8.0
[0.7.1]: https://github.com/OneMoreLint/kotachi/compare/v0.7.0...v0.7.1
[0.7.0]: https://github.com/OneMoreLint/kotachi/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/OneMoreLint/kotachi/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/OneMoreLint/kotachi/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/OneMoreLint/kotachi/compare/v0.3.1...v0.4.0
[0.3.1]: https://github.com/OneMoreLint/kotachi/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/OneMoreLint/kotachi/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/OneMoreLint/kotachi/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/OneMoreLint/kotachi/releases/tag/v0.1.0
