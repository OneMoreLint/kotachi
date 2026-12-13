# fake-implementation

**Profile:** experimental (opt-in: `--profile experimental` or `--only fake-implementation`) · **Category:** Dead & hollow layers

On the corpus 2 of 2 labeled findings are true (95% Wilson [0.34, 1.00]). The default profile needs at
least 30.

A function production reaches whose whole body is a constant, under a comment that calls it a
placeholder. Callers run on fake data and nothing fails. Agents leave these behind when they
"stub out" a dependency: `// In a real implementation this would call the API`, `return null`.

```text
error[fake-implementation]: `PaymentService.charge` returns `true` under a placeholder comment
  --> src/main/kotlin/demo/Services.kt:19:17
   |
19 |     suspend fun charge(amount: Long): Boolean {
   |                 ^^^^^^
   = evidence: the whole body returns `true` (at most after logging or waiting) at src/main/kotlin/demo/Services.kt:19:47
   = evidence: the comment says: "simulate the gateway"
   = evidence: production code calls it (1 reference)
   = fix: implement `charge`, or make it fail loudly (`TODO("…")` or a thrown exception) until it is implemented, …
```

A constant is a literal, `null`, `Unit`, an enum entry, `emptyList()`, `listOf(...)`, `mapOf(...)`,
`emptyFlow()`, `Result.success(...)`, `Optional.empty()`, a `to` pair, or a constructor call, all with
constant arguments; an empty body counts for a `Unit` function. Before it, the body may only log
(`logger.info`, `Log.d`, `Timber`), print or wait (`delay`, `Thread.sleep`).

The comment is on the function, inside it, after it on its last line, or on its class. It calls the
function a placeholder when it says "in a real implementation", "real/actual implementation",
"for now", "placeholder", "stub", "simulate", "mock", "dummy", "fake", "hardcoded",
"not implemented", "TODO", "FIXME", "would normally" or "temporary".

## When it stays silent

Variants in [`tests/fixtures/fake-implementation/variants/`](../../tests/fixtures/fake-implementation/variants/):

- production code does not reach it (that is `unwired-code`'s finding);
- the body computes its result, or no comment calls it a placeholder; a comment on the class counts only
  when it calls the code unfinished ("for now", "placeholder", "stub", "not implemented"), since it also
  describes the class's data ("responses carry a fake signature");
- a comment says the constant is intended: "no-op", "not needed", "nothing to do",
  "intentionally", "deliberately", "on purpose", "by design", "not supported";
- it is open, abstract, an interface member's default body, `expect`/`actual`/`external` or `main`;
- its class is named as a stand-in: `Fake*`, `Mock*`, `Stub*`, `Dummy*`, `Noop*`, `Null*`,
  `Empty*`, `Disabled*`, `InMemory*`, `Preview*`, `Test*`, or `*Fake`, `*Mock`, `*Stub`, `*Noop`, `*Dummy`;
- it is a Compose `@Preview`.

## Fix

Implement the function, or make it fail loudly (`TODO("…")` or a thrown exception) until it is
implemented, so that callers do not run on a fake result.
