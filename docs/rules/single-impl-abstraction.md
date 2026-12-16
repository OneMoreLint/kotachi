# single-impl-abstraction

**Profile:** experimental · **Severity:** warning · **Category:** Hollow layers · **Precision:** 1.00 (8/8, 95% CI [0.68, 1.00]; < 30 findings)

An interface or abstract class with exactly one concrete implementation in the same Gradle project and no test double (`FooService` + `FooServiceImpl` indirection that nothing uses).

```text
warning[single-impl-abstraction]: interface `UserRepository` has one implementation, `UserRepositoryImpl`, and no test double
 --> src/main/kotlin/demo/Services.kt:4:11
  |
4 | interface UserRepository {
  |           ^^^^^^^^^^^^^^
   = evidence: the only implementation: `UserRepositoryImpl` at src/main/kotlin/demo/Services.kt:8:7, in the same Gradle project
   = evidence: no other class, object or object expression implements `UserRepository`, in production or tests, and no test mocks it
   = fix: delete interface `UserRepository` and use `UserRepositoryImpl` directly (rename it to `UserRepository` if that name reads better)
   = legit if: something kotachi cannot see implements it (Java, generated code, another build), or it marks a deliberate seam; then add `// kotachi-ignore[single-impl-abstraction]: <why>`
```

## Fix

Delete the interface and use the implementation directly (rename it if the interface name reads better), or merge an abstract class into its sole subclass. Extract the abstraction again when a second implementation appears.

## When it stays silent

Guards are tested under [`tests/fixtures/single-impl-abstraction/variants/`](../../tests/fixtures/single-impl-abstraction/variants/) and [`across-modules/`](../../tests/fixtures/single-impl-abstraction/across-modules/):

- Has a second implementation (including an object expression).
- Tests implement or mock it (`mockk<T>()`, `mock(T::class.java)`, `spyk`, `Mockito.spy`, or `@MockK`/`@Mock`/`@MockBean`/`@SpyK` fields).
- Its sole implementation is an object expression, or is itself `open`, `abstract`, or an interface.
- The implementation lives in another Gradle project (module boundary / dependency inversion).
- `fun interface`, `sealed`, `expect`/`actual`/`external`, framework-annotated, referenced from Java or resources (service loaders), or public API of a published module.

## Suppression

```kotlin
// kotachi-ignore[single-impl-abstraction]: seam for external plugin implementations
interface PaymentGateway
```

Use `// kotachi-ignore-file[single-impl-abstraction]: <reason>` or `@Suppress("kotachi:single-impl-abstraction")` with a `// <reason>` comment.
