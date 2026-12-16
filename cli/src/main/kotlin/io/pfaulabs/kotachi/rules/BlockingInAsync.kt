package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.Frame
import io.pfaulabs.kotachi.semantic.INJECTED_DISPATCHER
import io.pfaulabs.kotachi.semantic.Pos
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import java.util.TreeMap

/**
 * Coroutine code that blocks its thread: a suspend function, or a suspend lambda handed to a
 * coroutine builder, that calls a blocking JDK/library function directly or through plain
 * (non-suspend) project functions, without moving the work to a blocking-friendly dispatcher.
 */
object BlockingInAsync : Rule {
    override val meta = RuleMeta(
        name = "blocking-in-async",
        category = "Async safety",
        profile = Profile.SLOP,
        severity = Severity.ERROR,
        summary = "Suspend functions and coroutine bodies that call blocking JDK/library functions, " +
            "directly or through project functions, without withContext(Dispatchers.IO).",
        fix = "move the blocking call into withContext(Dispatchers.IO), or use the suspending equivalent",
    )

    /** Blocking functions, by resolved name, with the suspending or offloaded alternative. */
    val BLOCKING: Map<String, String> = TreeMap(
        mapOf(
            "java.lang.Thread.sleep" to "use `delay(...)`, which suspends instead of blocking the thread",
            "kotlinx.coroutines.runBlocking" to
                "call the suspending code directly; " +
                "`runBlocking` inside a coroutine blocks the thread and can deadlock",
            "java.lang.Thread.join" to "wrap it in `withContext(Dispatchers.IO)` or use `Job.join()`",
            "java.lang.Process.waitFor" to "wrap it in `withContext(Dispatchers.IO)` or use `Process.onExit().await()`",
            "java.util.concurrent.Future.get" to
                "use `await()` from kotlinx-coroutines-jdk8, or wrap it in `withContext(Dispatchers.IO)`",
            "java.util.concurrent.CompletableFuture.get" to "use `await()` from kotlinx-coroutines-jdk8",
            "java.util.concurrent.CompletableFuture.join" to "use `await()` from kotlinx-coroutines-jdk8",
            "java.util.concurrent.CountDownLatch.await" to "use a `CompletableDeferred` or `Job.join()`",
            "java.util.concurrent.BlockingQueue.take" to "use a `Channel` and `receive()`",
            "java.util.concurrent.BlockingQueue.put" to "use a `Channel` and `send()`",
            "java.util.concurrent.Semaphore.acquire" to "use `kotlinx.coroutines.sync.Semaphore`",
            "java.net.http.HttpClient.send" to
                "use `sendAsync(...).await()`, or wrap it in `withContext(Dispatchers.IO)`",
            "okhttp3.Call.execute" to
                "use `enqueue` with a suspending adapter, or wrap it in `withContext(Dispatchers.IO)`",
            "java.sql.DriverManager.getConnection" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "javax.sql.DataSource.getConnection" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.sql.Statement.execute" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.sql.Statement.executeQuery" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.sql.Statement.executeUpdate" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.sql.PreparedStatement.execute" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.sql.PreparedStatement.executeQuery" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.sql.PreparedStatement.executeUpdate" to "wrap the JDBC work in `withContext(Dispatchers.IO)`",
            "java.net.URL.openStream" to "wrap it in `withContext(Dispatchers.IO)` or use a suspending HTTP client",
            "java.net.URLConnection.getInputStream" to
                "wrap it in `withContext(Dispatchers.IO)` or use a suspending HTTP client",
            "kotlin.io.readText" to "wrap file and URL reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.readBytes" to "wrap file and URL reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.readLines" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.writeText" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "kotlin.io.writeBytes" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "kotlin.io.appendText" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "kotlin.io.forEachLine" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.useLines" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.copyTo" to "wrap file copies in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.readText" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.readBytes" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.readLines" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.writeText" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.writeBytes" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.appendText" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "kotlin.io.path.copyTo" to "wrap file copies in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.readAllBytes" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.readAllLines" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.readString" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.write" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.writeString" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.copy" to "wrap file copies in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.move" to "wrap file moves in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.walk" to "wrap directory walks in `withContext(Dispatchers.IO)`",
            "java.nio.file.Files.lines" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "java.io.FileInputStream.read" to "wrap file reads in `withContext(Dispatchers.IO)`",
            "java.io.FileOutputStream.write" to "wrap file writes in `withContext(Dispatchers.IO)`",
            "java.io.BufferedReader.readLine" to "wrap the reads in `withContext(Dispatchers.IO)`",
            "org.bukkit.configuration.file.YamlConfiguration.loadConfiguration" to
                "wrap config file reads in `withContext(Dispatchers.IO)`",
            "org.bukkit.configuration.file.FileConfiguration.load" to
                "wrap config file reads in `withContext(Dispatchers.IO)`",
            "org.bukkit.configuration.file.FileConfiguration.save" to
                "wrap config file writes in `withContext(Dispatchers.IO)`",
        ),
    )

    /** Functions that run their lambda on another dispatcher when given one. */
    private val DISPATCHING = setOf(
        "ext|kotlinx.coroutines.withContext",
        "ext|kotlinx.coroutines.runInterruptible",
        "ext|kotlinx.coroutines.launch",
        "ext|kotlinx.coroutines.async",
        "ext|kotlinx.coroutines.invoke",
    )

    /**
     * Where a dispatcher meant for blocking work comes from ([Frame.dispatcher]). `Dispatchers.Default` is not
     * one: it has a thread per core, for CPU work. A dispatcher passed in is the caller's choice.
     */
    private val BLOCKING_POOLS = setOf(
        "ext|kotlinx.coroutines.Dispatchers.IO",
        "ext|kotlinx.coroutines.IO",
        "ext|kotlinx.coroutines.asCoroutineDispatcher",
        "ext|kotlinx.coroutines.newFixedThreadPoolContext",
        "ext|kotlinx.coroutines.newSingleThreadContext",
        INJECTED_DISPATCHER,
    )

    /** Coroutine builders whose body is not a coroutine-thread context to protect. */
    private val BRIDGES = setOf("ext|kotlinx.coroutines.runBlocking", "ext|kotlinx.coroutines.test.runTest")

    private const val MAX_DEPTH = 4
    private const val SHOWN_CALLS = 5

    /** Where a call runs, relative to the declaration that contains it. */
    private sealed interface Context {
        /** Part of the declaration's own body. */
        data object Body : Context

        /** Inside a suspend lambda that is a coroutine body (index among the declaration's coroutine bodies). */
        data class Coroutine(val frame: Frame) : Context

        /** Moved to a dispatcher meant for blocking work. */
        data object Offloaded : Context

        /** Not coroutine code: a thread, a callback, an object, or the body of `runBlocking`. */
        data object Elsewhere : Context
    }

    override fun check(program: Program): List<Finding> {
        val graph = CallGraph(program)
        val findings = ArrayList<Finding>()
        // Suspend functions.
        for (decl in program.decls.values) {
            if (decl.kind != DeclKind.FUN || "suspend" !in decl.flags || "main" in decl.flags) {
                continue
            }

            if (program.isTest(decl) || program.isGenerated(decl)) {
                continue
            }

            if (graph.alwaysOffloadedByCallers(decl.key)) {
                continue
            }

            val body = program.outgoing[decl.key].orEmpty().filter { graph.context(it) == Context.Body }
            val hits = graph.blockingFrom(body, decl.key)
            if (hits.isNotEmpty()) {
                findings += finding(program, decl, null, hits)
            }
        }

        // Coroutine bodies: suspend lambdas inside any production declaration.
        for (decl in program.decls.values) {
            if (program.isTest(decl) || program.isGenerated(decl)) {
                continue
            }

            val byCoroutine = TreeMap<Pos, MutableList<Ref>>()
            val frameByPos = TreeMap<Pos, Frame>()
            for (ref in program.outgoing[decl.key].orEmpty()) {
                if (ref.kind != RefKind.CALL) {
                    continue
                }

                val context = graph.context(ref) as? Context.Coroutine ?: continue
                val at = context.frame.pos ?: ref.pos
                byCoroutine.getOrPut(at) { ArrayList() }.add(ref)
                frameByPos.putIfAbsent(at, context.frame)
            }

            val seenCallees = TreeMap<String, Int>()
            for ((at, refs) in byCoroutine) {
                val frame = frameByPos.getValue(at)
                val callee = frame.callee.orEmpty()
                val ordinal = (seenCallees[callee] ?: 0) + 1
                seenCallees[callee] = ordinal
                val hits = graph.blockingFrom(refs, decl.key)
                if (hits.isNotEmpty()) {
                    findings += finding(program, decl, frame, hits, "$callee:$ordinal")
                }
            }
        }

        return findings
    }

    private class Hit(val chain: List<Ref>, val blocking: Ref)

    private class CallGraph(val program: Program) {
        fun context(ref: Ref): Context {
            for (frame in ref.frames) {
                when {
                    // A local function runs where the code around it calls it.
                    frame.kind == "local-fun" -> continue

                    frame.kind != "lambda" -> return Context.Elsewhere

                    frame.inline -> continue

                    frame.callee in BRIDGES -> return Context.Elsewhere

                    frame.callee in DISPATCHING && frame.dispatcher in BLOCKING_POOLS -> return Context.Offloaded

                    offloadedByChain(frame) -> return Context.Offloaded

                    // A suspend lambda handed to no call (a default value, a property) runs where its caller runs it.
                    frame.suspend && frame.callee != null -> return Context.Coroutine(frame)

                    else -> return Context.Elsewhere
                }
            }

            return Context.Body
        }

        private fun offloadedByChain(frame: Frame): Boolean = "ext|kotlinx.coroutines.flow.flowOn" in frame.chained &&
            frame.chained.any { it.startsWith("arg:") && it.removePrefix("arg:") in BLOCKING_POOLS }

        /** A suspend function whose every production caller already moved to a blocking dispatcher. */
        fun alwaysOffloadedByCallers(key: String): Boolean {
            val calls = program.incoming[key].orEmpty().filter { it.kind == RefKind.CALL && !program.isTestRef(it) }
            return calls.isNotEmpty() && calls.all { context(it) == Context.Offloaded }
        }

        /**
         * The body a call to an abstract member runs when production has exactly one implementation of it
         * (`store.load()` through an interface). With several, which one runs is the caller's choice.
         */
        private fun soleImplementation(callee: Decl): List<String> {
            if (callee.modality != "abstract") {
                return emptyList()
            }

            val implementations = program.overriders[callee.key].orEmpty().mapNotNull { program.decls[it] }
                .filter { !program.isTest(it) }
            val sole = implementations.singleOrNull()?.takeIf { it.modality != "abstract" }
            return listOfNotNull(sole?.key)
        }

        /** Blocking calls reachable from [start] through plain project functions, each with its call chain. */
        fun blockingFrom(start: List<Ref>, root: String): List<Hit> {
            val hits = ArrayList<Hit>()
            val seen = sortedSetOf(root)
            var layer = start.map { it to emptyList<Ref>() }
            var depth = 0
            while (layer.isNotEmpty() && depth <= MAX_DEPTH) {
                val next = ArrayList<Pair<Ref, List<Ref>>>()
                for ((ref, chain) in layer) {
                    if (ref.kind != RefKind.CALL) {
                        continue
                    }

                    val target = ref.to
                    if (target.startsWith("ext|")) {
                        if (target.removePrefix("ext|") in BLOCKING) {
                            hits += Hit(chain, ref)
                        }

                        continue
                    }

                    val callee = program.decls[target] ?: continue
                    // A suspend callee is a root of its own and is reported there.
                    if ("suspend" in callee.flags || !seen.add(target)) {
                        continue
                    }

                    val bodies = listOf(target) + soleImplementation(callee)
                    for (inner in bodies.flatMap { program.outgoing[it].orEmpty() }) {
                        if (context(inner) == Context.Body) {
                            next += inner to (chain + ref)
                        }
                    }
                }

                layer = next
                depth++
            }

            return hits.distinctBy { it.blocking.pos }
        }
    }

    private fun finding(
        program: Program,
        decl: Decl,
        coroutine: Frame?,
        hits: List<Hit>,
        frameId: String? = null,
    ): Finding {
        val name = program.displayName(decl)
        val blockingNames = hits.map { it.blocking.to.removePrefix("ext|") }.distinct()
        val shownNames = blockingNames.joinToString(", ") { "`$it`" }
        val direct = hits.all { it.chain.isEmpty() }
        val how = if (direct) "calls" else "reaches"
        val (message, pos, key) = if (coroutine == null) {
            Triple(
                "suspend function `$name` " +
                    "$how blocking ${if (blockingNames.size == 1) "function" else "functions"} $shownNames",
                decl.pos,
                decl.key,
            )
        } else {
            val builder = simpleName(checkNotNull(coroutine.callee))
            Triple(
                "coroutine body passed to `$builder` in `$name` $how blocking " +
                    "${if (blockingNames.size == 1) "function" else "functions"} $shownNames",
                hits.first().let { (it.chain.firstOrNull() ?: it.blocking).pos },
                "${decl.key}#coroutine:$frameId",
            )
        }
        val evidence = ArrayList<String>()
        for (hit in hits.take(SHOWN_CALLS)) {
            if (hit.chain.isEmpty()) {
                evidence += "`${hit.blocking.to.removePrefix("ext|")}` called at ${hit.blocking.pos}"
            } else {
                val steps = hit.chain.joinToString(" -> ") { ref ->
                    "`${program.decls[ref.to]?.let { program.displayName(it) } ?: ref.to}` (${ref.pos})"
                }
                evidence += "call chain: $steps -> `${hit.blocking.to.removePrefix("ext|")}` at ${hit.blocking.pos}"
            }
        }

        if (hits.size > SHOWN_CALLS) {
            evidence += "and ${hits.size - SHOWN_CALLS} more blocking calls"
        }

        evidence += "no `withContext(Dispatchers.IO)`, `runInterruptible` or `flowOn` around these calls"
        val advice = BLOCKING[blockingNames.first()] ?: meta.fix
        return Finding(
            rule = meta,
            key = key,
            message = message,
            pos = pos,
            evidence = evidence,
            fix = if (direct) {
                advice
            } else {
                "wrap the call to the blocking helper in `withContext(Dispatchers.IO)`, " +
                    "or make the helper suspend and offload inside it ($advice)"
            },
            legitIf = "this code only ever runs on a dispatcher meant for blocking work; " +
                "then say so with `// kotachi-ignore[blocking-in-async]: <which dispatcher>`",
        )
    }
}
