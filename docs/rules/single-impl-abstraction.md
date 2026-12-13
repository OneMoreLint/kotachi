# single-impl-abstraction

**Profile:** experimental (opt-in: `--profile experimental` or `--only single-impl-abstraction`) · **Category:** Hollow layers

On the corpus 8 of 8 labeled findings are true, and 1 more is unsure (95% Wilson [0.68, 1.00]). The
default profile needs at least 30.

An interface or abstract class with exactly one implementation, a class or object in the same
Gradle project, and no test double. Every reader pays for the indirection; nothing uses it. Agents
write `FooService` next to `FooServiceImpl` by default, for a second implementation that never comes.

```text
warning[single-impl-abstraction]: interface `UserRepository` has one implementation, `UserRepositoryImpl`, and no test double
 --> src/main/kotlin/demo/Services.kt:4:11
  |
4 | interface UserRepository {
  |           ^^^^^^^^^^^^^^
   = evidence: the only implementation: `UserRepositoryImpl` at src/main/kotlin/demo/Services.kt:8:7, in the same Gradle project
   = evidence: no other class, object or object expression implements `UserRepository`, in production or tests, and no test mocks it
   = fix: delete interface `UserRepository` and use `UserRepositoryImpl` directly (rename it to `UserRepository` if that name reads better); …
```

A test double is a class or object in test code that implements it, a mock of it
(`mockk<T>()`, `mock(T::class.java)`, `spyk`, `Mockito.spy`), or a test field annotated
`@MockK`, `@Mock`, `@MockBean` or `@SpyK` of its type.

## When it stays silent

Variants in [`tests/fixtures/single-impl-abstraction/variants/`](../../tests/fixtures/single-impl-abstraction/variants/)
and the [`across-modules`](../../tests/fixtures/single-impl-abstraction/across-modules/) case:

- it has a second implementation, an object expression included;
- tests implement it or mock it;
- its only implementation is an object expression (a function with names), or is itself open,
  abstract or an interface (a hierarchy);
- the implementation lives in another Gradle project (an inverted dependency between modules);
- it is a `fun interface` (lambdas implement it), `sealed`, or `expect`/`actual`/`external`;
- it has a framework annotation, its name appears in Java sources or in a resource
  (service loaders), or it is public API of a published module.

## Fix

Delete the interface and use the implementation directly, renamed if its name reads better;
merge an abstract class into its only subclass. Extract the abstraction again when a second
implementation appears.
