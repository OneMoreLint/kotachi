# blocking-in-async

**Profile:** slop · **Category:** Async safety

A suspend function, or a suspending coroutine body (`launch { }`, `async { }`,
`flow { }`), that calls a blocking JDK or library function, directly or through plain
(non-suspend) project functions, without moving the work to a dispatcher meant for
blocking. It blocks a thread of `Dispatchers.Default` or, worse, of a single-threaded
dispatcher such as `runBlocking`'s or the main thread.

Agents mark functions `suspend` because their callers are coroutines and then call
`File.readText`, `Process.waitFor` or JDBC inside.

```text
error[blocking-in-async]: suspend function `Service.loadConfig` reaches blocking function `kotlin.io.readText`
  --> src/main/kotlin/demo/Service.kt:21:17
   = evidence: call chain: `Service.parseConfig` (…:21:40) -> `Service.readRaw` (…:23:41) -> `kotlin.io.readText` at …:25:62
   = evidence: no `withContext(Dispatchers.IO)`, `runInterruptible` or `flowOn` around these calls
```

The table of blocking functions is in [`BlockingInAsync.kt`](../../cli/src/main/kotlin/io/github/onemorelint/kotachi/rules/BlockingInAsync.kt):
`Thread.sleep`, `runBlocking`, `Thread.join`, `Process.waitFor`, `Future.get`,
`CompletableFuture.get/join`, `CountDownLatch.await`, `BlockingQueue.take/put`,
`Semaphore.acquire`, `HttpClient.send`, OkHttp `Call.execute`, JDBC, `URL.openStream`,
`kotlin.io`/`java.nio.file.Files` reads and writes, and Bukkit's `YamlConfiguration.loadConfiguration`
and `FileConfiguration.load/save`. Calls are matched by their resolved symbol, not by name. The
search follows plain project functions up to four calls deep; a suspend callee is reported on its
own. A call to an interface or abstract member follows its implementation when production has
exactly one (`store.load()` through a `Store` interface).

Which dispatcher a call moves to is read from the value it is given, not from its name: the
dispatcher is followed through `val`s (`private val db = executor.asCoroutineDispatcher()`),
`+` and `limitedParallelism`.

## When it stays silent

Variants in [`tests/fixtures/blocking-in-async/variants/`](../../tests/fixtures/blocking-in-async/variants/):

- the call is inside `withContext(<dispatcher>)`, `launch(<dispatcher>)`, `async(<dispatcher>)`, `<dispatcher> { }` or `runInterruptible`, or inside a flow with `flowOn(<dispatcher>)`, where the dispatcher is meant for blocking work: `Dispatchers.IO`, a pool from `asCoroutineDispatcher()`, `newFixedThreadPoolContext` or `newSingleThreadContext`, or one passed in through a parameter (`launch(ioDispatcher)`), the caller's choice; a combined context (`NonCancellable + Dispatchers.IO`) counts. `Dispatchers.Default` (a thread per core, for CPU work), `Main` and `Unconfined` do not count, under any name;
- the call goes through an interface or abstract member with several production implementations: which one runs is the caller's choice;
- the code is a suspend lambda kept in a property or a default value: it runs where its caller runs it;
- every production caller of the suspend function already calls it on such a dispatcher;
- the code runs in `runBlocking { }` (a bridge from blocking code), a thread, or a callback; a plain non-suspend function is never called "async";
- the blocking call is more than four plain calls away;
- the code is test code or generated.

## Fix

Wrap the blocking part in `withContext(Dispatchers.IO) { }`, or use the suspending
equivalent (`delay`, `await()`, a `Channel`, a suspending HTTP client).
