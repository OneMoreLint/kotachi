# unwired-code

**Profile:** slop · **Category:** Dead code

Production declarations that nothing reachable from an entry point uses. kotachi marks
everything reachable from the build's roots, follows uses across every module and source
set, and reports what is left: one finding per dead cluster (code that only dead code
refers to), and a separate finding for code that only tests use.

Agents leave code behind when they replace an approach halfway: the old helper, the
second overload, the class that was going to be wired in. It compiles, its tests pass, and
nothing calls it.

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

## Entry points

- `main` functions and the Gradle `application` main class;
- the public API of published modules (`maven-publish`, `java-gradle-plugin`, vanniktech
  publish, plugin-publish, or explicit API mode), and of every module that a module left out with
  `--exclude` depends on, directly or through other modules;
- declarations with a framework annotation (anything outside Kotlin's, the JDK's, Compose's runtime
  (`@Composable`, `@Stable`), Android's `android.annotation` and the common nullness/visibility
  annotation packages, plus `@PostConstruct`, `@PreDestroy` and `@Resource`), and properties of such
  classes. Opt-in markers (`@ExperimentalMaterial3Api`, any annotation marked `@RequiresOptIn`) and
  DSL markers never count. Four more kinds of annotation do not count:
  - in a module with Dagger, Hilt or Guice on its classpath, the injection annotations (`@Inject`
    on a class, constructor or property, `@Singleton`, `@HiltViewModel`, `@AndroidEntryPoint`, Hilt
    scopes): the injector creates the class only for an injection site, which names it. The
    factories Dagger and Hilt generate for every injectable class do not count as Java that names
    it either. `@Inject` on a function does count: the injector calls it;
  - an annotation the project declares itself, that is not meta-annotated by a framework and
    that no code, Java or resource names except to annotate: nothing can act on it;
  - a codec request (`@Serializable`, Moshi's `@JsonClass`, Kora's `@Json`) on a class without
    supertypes, which only code that names the class can (de)serialize;
  - an annotation on a member (`@EventHandler`, `@Inject`) of a class that has no framework
    annotation itself: the framework calls it on an instance someone creates or registers, so
    the member comes alive with its class and does not keep it alive. Test runners and JMH,
    which create the class themselves, are the exception;
- names that appear in the code of Java sources (not their comments; protocol buffer and gRPC
  stubs are skipped), in resources (`META-INF/services`, Spring and other configuration), or in
  Kotlin string literals (`Class.forName("…")`, and the imports of source code a test compiles from
  a string, as annotation processor tests do). An override is not kept alive by its name: it
  lives with its class;
- Android: classes named in the module's manifests (`android:name`, `backupAgent`,
  `targetActivity`, …) and the instrumentation runner; names in the source sets of the flavors
  and build types kotachi does not analyze (it analyzes one debug variant).
- `external` declarations, `actual typealias`es and top-level operators. An `expect` and its
  `actual` count as one declaration, used when either is; the other targets' sources count only
  where they use a name, not where they declare one.

A live member keeps its class alive, not the other way round. A live class keeps alive what
the runtime calls without a reference: enum entries, companions, constructor properties,
operators, overrides of live or external members, and properties that register themselves
with their class (`val byName = index(...)` in table DSLs).

Constructor properties come alive with their class only where something may read them
without a reference: in data and value classes, in classes with a framework annotation (on the
class or the property), in classes created by code kotachi cannot see (Java, a resource, a
framework), in classes handed to a call as a type (`fromJson<Page>()`), and in every class of a
module that has a reflective serializer (Jackson, Gson, Moshi, Firebase) on its classpath.
Elsewhere an unread constructor property is reported like a body property; a named argument
(`Window(withBack = true)`) passes it a value and reads nothing.

## When it stays silent

Each guard has a variant in [`tests/fixtures/unwired-code/variants/`](../../tests/fixtures/unwired-code/variants/):

- generated code (generated source roots, `@generated`/`DO NOT EDIT` headers) is never reported; references from it count as uses, except to a class without supertypes, which only code that names it can use (a generated codec or row mapper names every class it is for);
- `@VisibleForTesting` declarations are not reported as test-only;
- test-support modules (named `*-tests`, `testing`, `test-utils`, … or used only by other modules' tests) are test code;
- `@Suppress("unused")` with a reason, and `kotachi-ignore` with a reason, silence it.

A `@file:Suppress("unused")` (or the like) without a reason is itself reported once, at the
annotation, with the number of unreachable declarations it hides.

## Fix

Delete the cluster. If the code was meant to be used, wire it in from production code. For
test-only code, move it into the test source set, or call it from production code.

`kotachi fix` deletes a dead cluster by itself: each declaration with its KDoc, annotations and the `//`
comment lines right above it, the overrides of a dead interface or abstract member, the imports of what it
deletes, and a file left with no code. It leaves test-only code, constructor properties (call sites pass them)
and `actual` declarations alone, and backs out a deletion that breaks the build.
