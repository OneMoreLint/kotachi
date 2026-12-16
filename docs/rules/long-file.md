# long-file

**Profile:** architecture · **Severity:** warning · **Category:** Architecture

Production Kotlin files with more than 800 lines of code (excluding blank lines and comment-only lines).

```text
warning[long-file]: `Constants.kt` has 802 lines of code (limit 800)
 --> src/main/kotlin/demo/Constants.kt:1:1
  |
1 | package demo
  | ^
   = evidence: 801 top-level declarations in this file
   = fix: split the file along the responsibilities it mixes
   = legit if: the file is one cohesive unit (a parser, a table of data); then add `// kotachi-ignore-file[long-file]: <why>`
```

## Fix

Split the file along the responsibilities it mixes.

## When it stays silent

Fixture: [`tests/fixtures/long-file/`](../../tests/fixtures/long-file/).

- Blank lines and comment-only lines (including KDoc) do not count toward the 800-line limit.
- Test files and generated files are skipped.

## Suppression

```kotlin
// kotachi-ignore-file[long-file]: cohesive single-pass protocol parser
```

`@file:Suppress("kotachi:long-file")` works the same with a `// <reason>` comment on the line above.
