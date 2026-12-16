# wide-directory

**Profile:** architecture · **Severity:** warning · **Category:** Architecture

Directories with more than 30 production Kotlin files directly inside, flagging flat piles of files instead of structured packages.

```text
warning[wide-directory]: `src/main/kotlin/demo` holds 31 Kotlin files directly (limit 30)
 --> src/main/kotlin/demo/Handler1.kt:1:1
  |
1 | package demo
  | ^
   = evidence: files: Handler1.kt, Handler10.kt, Handler11.kt, Handler12.kt, Handler13.kt and 26 more
   = fix: group the files into subpackages by the feature or layer they belong to
   = legit if: the files are interchangeable instances of one kind (one class per SQL dialect); then add `// kotachi-ignore-file[wide-directory]: <why>` to a file in `src/main/kotlin/demo`
```

## Fix

Group the files into subpackages by feature or layer.

## When it stays silent

Fixture: [`tests/fixtures/wide-directory/`](../../tests/fixtures/wide-directory/).

- Only `.kt` files directly inside the directory count; subdirectories (such as Gradle modules) never count.
- Test files and generated files are excluded.

## Suppression

```kotlin
// kotachi-ignore-file[wide-directory]: one independent handler file per SQL dialect
```

Place the comment (or `@file:Suppress("kotachi:wide-directory")` with a `// <reason>` comment) in any file in that directory.
