# overwide-contract

**Profile:** slop · **Severity:** error · **Category:** Overwide interfaces · **Precision:** 0.97 (31/32, 95% CI [0.84, 0.99]) · **Autofix:** yes

A nullable parameter (`T?`) or nullable extension receiver that no call in the whole program, tests included, passes `null` or a nullable value to. Every `?.`, `?:`, and null check inside becomes dead code.

```text
error[overwide-contract]: `name` of `greet` admits `null`, but no call passes it
 --> src/main/kotlin/demo/Greeting.kt:4:11
  |
4 | fun greet(name: String?): String = "hello, " + (name ?: "stranger")
  |           ^^^^^^^^^^^^^
   = evidence: 2 production calls and 1 test call pass a value whose type rules out `null`: …
   = evidence: `greet` is not overridable, not passed around as a value, and not public API of a published module
   = fix: change `name: String?` to `name: String` and delete the null handling of `name` in `greet`
   = legit if: callers kotachi cannot see (Java, reflection, another build) pass null; then say so with `// kotachi-ignore[overwide-contract]: <who passes null>`
```

Also checks nullable extension receivers (`fun Int?.percentOf()`), primary constructor parameters of final single-constructor classes, and forwarding wrappers (if an outer parameter is also reported, forwarding it counts as non-null).

## Fix

Tighten `T?` to `T` and delete the null handling inside the function.

**Autofix:** `kotachi fix` turns `name: T? = null` into `name: T` and removes the follow-up null checks K2 flags as needless (`?.` → `.`, `!!`, `?: fallback`, branchless `if (x == null)`). Remaining checks (`x != null`, `null ->` in `when`) cause that parameter to be backed out cleanly with the location noted.

## When it stays silent

Guards are tested under [`tests/fixtures/overwide-contract/variants/`](../../tests/fixtures/overwide-contract/variants/):

- Any call passes `null`, a nullable type, a Java platform type (`String!`), or an unbounded type parameter (tests included).
- A call omits a parameter whose default value can be `null`.
- The function is used as a value (`::greet`), or is `open`, `abstract`, `override`, overridden, an interface member, `expect`/`actual`/`external`, an operator, or `main`.
- The function has a framework annotation, is referenced from Java sources, or is public API of a published module.
- For constructors: the class is `open`, `abstract`, `data` (`copy`), has secondary constructors, has a framework annotation, is passed as a type/class literal (`fromJson<Page>()`), or the parameter is a `var` property.
- Only tests call it (reported by [`unwired-code`](unwired-code.md) instead).

## Suppression

```kotlin
// kotachi-ignore[overwide-contract]: Java callers pass null reflectively
fun greet(name: String?): String = "hello, " + (name ?: "stranger")
```

Use `// kotachi-ignore-file[overwide-contract]: <reason>` for a whole file, or `@Suppress("kotachi:overwide-contract")` with an adjacent `// <reason>` comment.
