# blocking-in-async

**Profile:** slop · **Severity:** error · **Category:** Async safety · **Precision:** 0.89 (32/36, 95% CI [0.75, 0.96])

A `suspend` function or coroutine body (`launch`, `async`, `flow`) that reaches a blocking JDK or library call — directly or up to 4 plain calls deep — without offloading to a blocking dispatcher.

```text
error[blocking-in-async]: suspend function `Service.loadConfig` reaches blocking function `kotlin.io.readText`
  --> src/main/kotlin/demo/Service.kt:21:17
   |
21 |     suspend fun loadConfig(): String = parseConfig()
   |                 ^^^^^^^^^^
   = evidence: call chain: `Service.parseConfig` (…:21:40) -> `Service.readRaw` (…:23:41) -> `kotlin.io.readText` at …:25:62
   = evidence: no `withContext(Dispatchers.IO)`, `runInterruptible` or `flowOn` around these calls
   = fix: wrap the call to the blocking helper in `withContext(Dispatchers.IO)`, or make the helper suspend and offload inside it (wrap file and URL reads in `withContext(Dispatchers.IO)`)
   = legit if: this code only ever runs on a dispatcher meant for blocking work; then say so with `// kotachi-ignore[blocking-in-async]: <which dispatcher>`
```

Matches resolved symbols (full table in [`BlockingInAsync.kt`](../../cli/src/main/kotlin/io/github/onemorelint/kotachi/rules/BlockingInAsync.kt)): `Thread.sleep`, `runBlocking`, `Thread.join`, `Process.waitFor`, `Future.get`, `CompletableFuture.get/join`, `CountDownLatch.await`, `BlockingQueue.take/put`, `Semaphore.acquire`, `HttpClient.send`, OkHttp `Call.execute`, JDBC, `URL.openStream`, `kotlin.io`/`java.nio.file.Files` I/O, and Bukkit YAML/file config I/O. Follows single-implementation interfaces and resolves dispatchers through `val`s, `+`, and `limitedParallelism`.

## Fix

Offload the blocking work with `withContext(Dispatchers.IO) { }`, or replace it with a suspending API (`delay`, `await()`, `Channel`, suspending HTTP client).

## When it stays silent

Guards are tested under [`tests/fixtures/blocking-in-async/variants/`](../../tests/fixtures/blocking-in-async/variants/):

- Offloaded via `withContext`, `launch`, `async`, `<dispatcher> { }`, `runInterruptible`, or `flowOn` onto `Dispatchers.IO`, `asCoroutineDispatcher()`, `newFixedThreadPoolContext`, `newSingleThreadContext`, a parameter-injected dispatcher (`launch(ioDispatcher)`), or a combined context (`NonCancellable + Dispatchers.IO`). `Dispatchers.Default`, `Main`, and `Unconfined` do not count.
- Every production caller already invokes the `suspend` function on a blocking dispatcher.
- Called through an interface or abstract member with multiple production implementations.
- Inside a `suspend` lambda stored in a property or default argument, or inside `runBlocking`, a thread, a callback, or a non-`suspend` function.
- Blocking call is more than 4 plain calls away, or in test/generated code.

## Suppression

```kotlin
// kotachi-ignore[blocking-in-async]: always invoked on the dedicated IO worker dispatcher
suspend fun loadConfig(): String = parseConfig()
```

Use `// kotachi-ignore-file[blocking-in-async]: <reason>` for a whole file, or `@Suppress("kotachi:blocking-in-async")` with an adjacent `// <reason>` comment.
