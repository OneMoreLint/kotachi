# fake-implementation

**Profile:** experimental · **Severity:** error · **Category:** Dead & hollow layers · **Precision:** 1.00 (2/2, 95% CI [0.34, 1.00]; < 30 findings)

A production-reachable function whose entire body returns a constant (or does nothing) under a comment calling it a placeholder — leaving callers silently running on stubbed data.

```text
error[fake-implementation]: `PaymentService.charge` returns `true` under a placeholder comment
  --> src/main/kotlin/demo/Services.kt:19:17
   |
19 |     suspend fun charge(amount: Long): Boolean {
   |                 ^^^^^^
   = evidence: the whole body returns `true` (at most after logging or waiting) at src/main/kotlin/demo/Services.kt:19:47
   = evidence: the comment says: "simulate the gateway"
   = evidence: production code calls it (1 reference)
   = fix: implement `charge`, or make it fail loudly (`TODO("…")` or a thrown exception) until it is implemented, so callers do not run on a fake result
   = legit if: the constant is the real behavior (a default or a no-op by design); then reword the comment to say so, or add `// kotachi-ignore[fake-implementation]: <why>`
```

Constants include literals, `null`, `Unit`/empty bodies, enum entries, `emptyList()`/`listOf(...)`/`mapOf(...)`/`emptyFlow()`, `Result.success(...)`, `Optional.empty()`, `to` pairs, and constant-arg constructors (optionally preceded only by logging, printing, or `delay`/`Thread.sleep`). Placeholder comments on/inside/after the function or on its class match markers such as `"in a real implementation"`, `"for now"`, `"placeholder"`, `"stub"`, `"simulate"`, `"mock"`, `"dummy"`, `"fake"`, `"hardcoded"`, `"not implemented"`, `"TODO"`, `"FIXME"`, `"would normally"`, or `"temporary"`.

## Fix

Implement the function, or make it fail loudly (`TODO("…")` or an exception) until implemented.

## When it stays silent

Guards are tested under [`tests/fixtures/fake-implementation/variants/`](../../tests/fixtures/fake-implementation/variants/):

- Unreachable from production code (reported by [`unwired-code`](unwired-code.md) instead).
- The body computes its result, or no placeholder comment is present (class-level comments require unfinished markers like `"for now"`/`"placeholder"`/`"stub"`/`"not implemented"` so data descriptions like `"fake signature"` are ignored).
- A comment explicitly marks the constant as intentional (`"no-op"`, `"intentionally"`, `"deliberately"`, `"on purpose"`, `"by design"`, `"not needed"`, `"nothing to do"`, `"not supported"`).
- `open`, `abstract`, interface default method, `expect`/`actual`/`external`, `main`, or Compose `@Preview`.
- Enclosing class is named as a stand-in (`Fake*`/`*Fake`, `Mock*`/`*Mock`, `Stub*`/`*Stub`, `Dummy*`/`*Dummy`, `Noop*`/`*Noop`, `Null*`, `Empty*`, `Disabled*`, `InMemory*`, `Preview*`, `Test*`).

## Suppression

```kotlin
// kotachi-ignore[fake-implementation]: sandbox mode intentionally approves all charges
suspend fun charge(amount: Long): Boolean = true
```

Or reword the comment to state the constant is intentional; `@Suppress("kotachi:fake-implementation")` with a `// <reason>` comment works the same.
