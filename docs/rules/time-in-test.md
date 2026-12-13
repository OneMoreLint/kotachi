# time-in-test

**Profile:** experimental · **Category:** Tests

On the corpus 33 of 52 labeled findings are true (precision 0.63, 95% Wilson [0.50, 0.75]); the `slop`
profile needs 0.80. The false ones wait for a clock kotachi cannot see, such as a database's `CURRENT_TIMESTAMP` or a file's modification time.

Unit tests that depend on the real clock:

- they sleep for real (`Thread.sleep`, `TimeUnit.sleep`, or `delay` outside `runTest`'s
  virtual time) in a test function that asserts, or
- they read the real clock (`System.nanoTime`, `currentTimeMillis`, `Instant.now()`,
  `Clock.System.now()`, `measureTime*`, `markNow`) inside an assertion, also when the reading is
  nested in another call there (`assertThat(Duration.ofNanos(System.nanoTime() - start))`,
  `assertTrue(expires.isAfter(Instant.now()))`) or passed along a fluent chain
  (`assertThat(expires).isAfter(Instant.now().plus(ttl))`).

Such tests are slow, and flaky on a loaded CI machine: the sleep is too short, or the
measured duration too long.

```text
warning[time-in-test]: test code `CacheTest.expires` sleeps for real (`Thread.sleep`) and then asserts
  --> src/test/kotlin/demo/CacheTest.kt:22:16
   = evidence: `java.lang.Thread.sleep` at src/test/kotlin/demo/CacheTest.kt:22:16 waits on the wall clock
   = evidence: assertions in `CacheTest.expires`: src/test/kotlin/demo/CacheTest.kt:23:9
```

Assertions are the functions of kotlin.test, JUnit, AssertJ, Hamcrest, Truth, Kotest, Strikt
and MockK (`assert*`, `should*`, `expect*`, `verify`, `fail`).

## When it stays silent

Variants in [`tests/fixtures/time-in-test/variants/`](../../tests/fixtures/time-in-test/variants/):

- `delay` under `runTest` (virtual time), unless moved to `Dispatchers.IO`/`Default`; a suspend helper's `delay` takes its caller's clock;
- a clock read with an explicit clock argument (`Instant.now(clock)`), or kept outside the assertion (logging);
- a sleep in the body of a `while`/`do-while` loop, a `for` loop that `break`s or a `repeat` that `return`s, even
  inside a lambda there: it paces a loop that polls the condition itself;
- a sleep in a concurrent worker the test starts (`launch { }`, `async { }`, `thread { }`, `Thread { }`, an executor task), or in a callback or object handed to the code under test: it simulates slow work, it does not hold the test up;
- tests without assertions;
- source sets and paths named for slow suites: integration, functional, e2e, acceptance, system, perf, benchmark, load, stress, soak, smoke.

## Fix

Use `runTest` with `delay`, a `TestTimeSource`, or an injected `Clock`; wait for the
condition itself (a latch, `join()`) instead of sleeping.
