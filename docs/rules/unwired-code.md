# unwired-code

**Profile:** slop · **Severity:** error · **Category:** Dead code · **Precision:** 1.00 (205/205, 95% CI [0.98, 1.00]) · **Autofix:** yes

Production declarations no entry point reaches across the whole Gradle build. Reports one finding per dead cluster (mutually referencing dead declarations) and a separate finding for production code used only by tests.

```text
error[unwired-code]: function `isEven` and 1 more declaration are never used: only dead code refers to them
 --> core/src/main/kotlin/demo/core/Cycle.kt:4:5
  |
4 | fun isEven(n: Int): Boolean = if (n == 0) true else isOdd(n - 1)
  |     ^^^^^^
   = evidence: entry points considered: main function: 2 declarations, first `main` at app/src/main/kotlin/demo/app/Main.kt:22:5; …
   = evidence: cluster member function `isEven` at core/src/main/kotlin/demo/core/Cycle.kt:4:5 (used only by `isOdd` at core/src/main/kotlin/demo/core/Cycle.kt:6:53)
   = evidence: cluster member function `isOdd` at core/src/main/kotlin/demo/core/Cycle.kt:6:5 (used only by `isEven` at core/src/main/kotlin/demo/core/Cycle.kt:4:53)
   = fix: delete `isEven`, `isOdd` together, or use function `isEven` from production code
   = legit if: code kotachi cannot see calls it (reflection, a framework, another build); then add `// kotachi-ignore[unwired-code]: <who calls it>` above it
```

## Fix

Delete the dead cluster, or wire it in from production code. For test-only declarations, move them to the test source set or annotate deliberate test seams with `@VisibleForTesting`.

**Autofix:** `kotachi fix` deletes unreachable clusters (declaration, KDoc, annotations, leading `//` comments, overrides of dead interface/abstract members, dead imports, and emptied files), verified with K2. Test-only code, constructor properties, and `actual` declarations are left for a person.

## When it stays silent

Guards are tested under [`tests/fixtures/unwired-code/variants/`](../../tests/fixtures/unwired-code/variants/):

- **Entry points & published API:** `main`, Gradle `application` main class, public API of published modules (`maven-publish`, `java-gradle-plugin`, vanniktech, plugin-publish, explicit API mode) and modules depended on by `--exclude`d projects.
- **Framework roots & declarative models:** built-in library packs from `deslop-jvm-core` (extensible via `[models]` files and inline `[models.<section>]` in `kotachi.toml`, with configurable `meta_annotations = "all" | "project" | "off"`). Separates `entry_annotations` (roots type + properties) from `instantiated_annotations` (`@Component`, `@Service`, `@Repository`, `@Singleton`, Koin `@Single`/`@Factory` — roots only the type and its overrides/annotated members while keeping unused public helpers checked). Resolves `member_ref_attributes` (Resilience4j `fallbackMethod`, `@Bean(initMethod)`, JUnit `@MethodSource`) and SpEL `expr_ref_attributes` (`@bean.method`, `#root.target.*`, `T(pkg.Type).*`). Excluded from rooting unused classes: opt-in/DSL markers, inert packages (including `@Composable`), unreferenced project-local annotations, `@Serializable`/`@JsonClass`/`@Json`, and `@Singleton` when Dagger/Guice is on the classpath.
- **Cross-language, resources, GraphQL, Android & KMP:** exact compiled sibling Java/Groovy/Scala bytecode (`BytecodeRefScanner`) when present, else sibling source identifiers (excluding comments and protobuf/gRPC/Dagger stubs); `META-INF/services`, `spring.factories`, `AutoConfiguration.imports`, `plugin.yml`/`paper-plugin.yml`, XML/YAML/properties, GraphQL SDL (`*.graphqls`), Kotlin string literals (`Class.forName`, compiler-test imports), Android manifests and non-analyzed variants, `external`, `actual typealias`, top-level operators, and `expect`/`actual` pairs.
- **Live-class members:** a live member keeps its class alive (not vice versa); a live class keeps its enum entries, companion, operators, overrides of live/external members, and self-registering DSL properties (`val byName = index(...)`). Constructor properties stay live with their class in `data`/`value` classes, framework/external/type-arg classes (`fromJson<Page>()`), and modules with Jackson/Gson/Moshi/Firebase on the classpath.
- **Tests & generated code:** generated roots/`@generated`/`DO NOT EDIT` files are never reported (references from them count, except to supertype-less classes); `@VisibleForTesting` is not flagged as test-only; test-support modules count as test code.
- **Suppressions:** `@Suppress("unused")` with a reason (bare `@file:Suppress("unused")` hiding dead code is reported once at the annotation).

## Suppression

```kotlin
// kotachi-ignore[unwired-code]: loaded reflectively by plugin host
class LegacyHook
```

Use `// kotachi-ignore-file[unwired-code]: <reason>` for a whole file, or `@Suppress("kotachi:unwired-code")` / `@Suppress("unused")` with an adjacent `// <reason>` comment.
