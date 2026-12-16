# time-in-test

**Profile:** experimental · **Severity:** warning · **Category:** Tests · **Precision:** 0.63 (33/52, 95% CI [0.50, 0.75]; below 0.80 bar)

Unit tests that sleep on the wall clock (`Thread.sleep`, `TimeUnit.sleep`, or `delay` outside `runTest`) before asserting, or assert against wall-clock readings (`System.nanoTime`, `currentTimeMillis`, `Instant.now()`, `Clock.System.now()`, `measureTime*`, `markNow`).

```text
warning[time-in-test]: test code `CacheTest.blockingDelay` sleeps for real (`delay`) and then asserts
  --> src/test/kotlin/demo/CacheTest.kt:71:9
   |
71 |         delay(10)
   |         ^^^^^
   = evidence: `kotlinx.coroutines.delay` at src/test/kotlin/demo/CacheTest.kt:71:9 waits on the wall clock, outside `runTest`'s virtual time
   = evidence: assertions in `CacheTest.blockingDelay`: src/test/kotlin/demo/CacheTest.kt:72:9
   = fix: run the test in `runTest { }`, where `delay` skips ahead in virtual time
   = legit if: the test measures real timing on purpose; then move it to an integration-test source set or add `// kotachi-ignore[time-in-test]: <why>`
```

Recognizes assertions from `kotlin.test`, JUnit, AssertJ, Hamcrest, Truth, Kotest, Strikt, and MockK (`assert*`, `should*`, `expect*`, `verify`, `fail`), including nested and fluent assertion chains. Kept in `experimental` because tests waiting for external clocks (e.g. DB `CURRENT_TIMESTAMP` or filesystem mtimes) are indistinguishable statically.

## Fix

Use `runTest` with `delay`, `TestTimeSource`, or an injected `Clock`; synchronize on a condition (`CountDownLatch`, `CompletableDeferred`, `join()`) instead of sleeping.

## When it stays silent

Guards are tested under [`tests/fixtures/time-in-test/variants/`](../../tests/fixtures/time-in-test/variants/):

- `delay` inside `runTest` virtual time (unless dispatched to `Dispatchers.IO`/`Default`); suspend helpers inherit their caller's clock.
- Clock reads passed an explicit clock (`Instant.now(clock)`), or reads outside assertions (e.g. logging).
- Sleeps pacing a polling loop (`while`/`do-while`, `for` with `break`, `repeat` with `return`, including inside lambdas).
- Sleeps inside concurrent workers (`launch`, `async`, `thread`, `Thread`, executors) or inside callbacks/fakes handed to the code under test.
- Tests without assertions, or slow-suite source sets/paths (`integration`, `functional`, `e2e`, `acceptance`, `system`, `perf`, `benchmark`, `load`, `stress`, `soak`, `smoke`).

## Suppression

```kotlin
// kotachi-ignore[time-in-test]: waits for filesystem mtime granularity
Thread.sleep(50)
```

Use `// kotachi-ignore-file[time-in-test]: <reason>` or `@Suppress("kotachi:time-in-test")` with a `// <reason>` comment.
