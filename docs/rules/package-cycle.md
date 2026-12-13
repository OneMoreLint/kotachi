# package-cycle

**Profile:** architecture · **Category:** Architecture

Packages of one source set that use each other's declarations in a cycle. Gradle forbids
cycles between modules, so inside a module the package is where layering rots. Imports
without a use do not count; test code and generated code do not count.

One finding per cycle (strongly connected component), at the first use that closes it, with
up to six edges as evidence.

In `architecture` because many well-kept Kotlin codebases split one component across packages on
purpose. Fixture: [`tests/fixtures/package-cycle/`](../../tests/fixtures/package-cycle/).

**Fix:** move what both packages need into a package they both depend on, or merge them.
