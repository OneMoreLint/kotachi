# long-file

**Profile:** architecture · **Category:** Architecture

Production Kotlin files with more than 800 lines of code. Blank lines and lines that hold
only comments, KDoc included, do not count; generated files and test code are skipped.

In `architecture` because a long file is sometimes one cohesive unit (a parser, a table of data).
Fixture: [`tests/fixtures/long-file/`](../../tests/fixtures/long-file/).

**Fix:** split the file along the responsibilities it mixes, or say why it is one unit with
`// kotachi-ignore-file[long-file]: <why>` or `@file:Suppress("kotachi:long-file")` under a comment saying why.
