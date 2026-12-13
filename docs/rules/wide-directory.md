# wide-directory

**Profile:** architecture · **Category:** Architecture

Directories with more than 30 production Kotlin files directly inside: a flat pile instead
of packages. Only files directly in the directory count, so a monorepo directory that holds
modules (directories) is never wide. Generated files and test code do not count.

In `architecture` because some directories hold interchangeable instances of one kind on purpose (one
class per SQL dialect). Fixture: [`tests/fixtures/wide-directory/`](../../tests/fixtures/wide-directory/).

**Fix:** group the files into subpackages by feature or layer.
