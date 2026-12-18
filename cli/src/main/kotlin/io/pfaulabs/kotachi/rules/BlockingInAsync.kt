package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.EXT_PREFIX
import io.pfaulabs.kotachi.semantic.Frame
import io.pfaulabs.kotachi.semantic.INJECTED_DISPATCHER
import io.pfaulabs.kotachi.semantic.Pos
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import java.util.TreeMap

/**
 * Coroutine code that blocks its thread: a suspend function, or a suspend lambda handed to a
 * coroutine builder, that calls a blocking JDK/library function (from declarative [LibraryModels])
 * directly or through plain (non-suspend) project functions, without moving the work to a
 * blocking-friendly dispatcher.
 */
internal object BlockingInAsync : Rule {
    override val meta = RuleMeta(
        name = "blocking-in-async",
        category = "Async safety",
        profile = Profile.SLOP,
        severity = Severity.ERROR,
        summary = "Suspend functions and coroutine bodies that call blocking JDK/library functions, " +
            "directly or through project functions, without withContext(Dispatchers.IO).",
        fix = "move the blocking call into withContext(Dispatchers.IO), or use the suspending equivalent",
    )

    private const val MAX_DEPTH = 4
    private const val SHOWN_CALLS = 5

    /** Where a call runs, relative to the declaration that contains it. */
    private sealed interface Context {
        /** Part of the declaration's own body. */
        data object Body : Context

        /** Inside a suspend lambda that is a coroutine body passed to [callee]. */
        data class Coroutine(val callee: String, val pos: Pos?) : Context

        /** Moved to a dispatcher meant for blocking work. */
        data object Offloaded : Context

        /** Not coroutine code: a thread, a callback, an object, or the body of `runBlocking`/`runTest`. */
        data object Elsewhere : Context
    }

    private class CoroutineGroup(val callee: String, val refs: MutableList<Ref> = ArrayList())

    private class CallStep(val ref: Ref, val chain: List<Ref>)

    private data class Hit(val chain: List<Ref>, val blocking: Ref)

    private class FindingHeader(val key: String, val message: String, val pos: Pos)

    override fun check(program: Program): List<Finding> {
        val graph = CallGraph(program)
        return checkSuspendFunctions(graph) + checkCoroutineBodies(graph)
    }

    private fun checkSuspendFunctions(graph: CallGraph): List<Finding> {
        val program = graph.program
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (decl.kind != DeclKind.FUN || "suspend" !in decl.flags || "main" in decl.flags) {
                continue
            }

            if (!program.isProduction(decl) || graph.alwaysOffloadedByCallers(decl.key)) {
                continue
            }

            val body = program.outgoing[decl.key].orEmpty().filter { graph.context(it) == Context.Body }
            val hits = graph.blockingFrom(body, decl.key)
            if (hits.isNotEmpty()) {
                findings += suspendFinding(program, decl, hits)
            }
        }

        return findings
    }

    private fun checkCoroutineBodies(graph: CallGraph): List<Finding> {
        val program = graph.program
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (!program.isProduction(decl)) {
                continue
            }

            val groups = TreeMap<Pos, CoroutineGroup>()
            for (ref in program.outgoing[decl.key].orEmpty()) {
                if (ref.kind != RefKind.CALL) {
                    continue
                }

                val context = graph.context(ref) as? Context.Coroutine ?: continue
                val at = context.pos ?: ref.pos
                groups.getOrPut(at) { CoroutineGroup(context.callee) }.refs += ref
            }

            val seenCallees = TreeMap<String, Int>()
            for (group in groups.values) {
                val ordinal = (seenCallees[group.callee] ?: 0) + 1
                seenCallees[group.callee] = ordinal
                val hits = graph.blockingFrom(group.refs, decl.key)
                if (hits.isNotEmpty()) {
                    findings += coroutineFinding(program, decl, group.callee, ordinal, hits)
                }
            }
        }

        return findings
    }

    private class CallGraph(val program: Program) {
        private val sem = program.models.semanticModels()
        private val schedulerMethods = sem.blockingSchedulerMethods()
        private val blockingSchedulers = sem.blockingSchedulerTokens()

        fun context(ref: Ref): Context {
            for (frame in ref.frames) {
                val callee = frame.callee
                when {
                    // A local function runs where the code around it calls it.
                    frame.kind == "local-fun" -> continue

                    frame.kind != "lambda" -> return Context.Elsewhere

                    frame.inline -> continue

                    isBlockingBridge(callee) -> return Context.Elsewhere

                    isBlockingScheduler(frame.dispatcher) -> return Context.Offloaded

                    offloadedByChain(frame) -> return Context.Offloaded

                    // A suspend lambda handed to no call (a default value, a property) runs where its caller runs it.
                    frame.suspend && callee != null -> return Context.Coroutine(callee, frame.pos)

                    else -> return Context.Elsewhere
                }
            }

            return Context.Body
        }

        private fun isBlockingBridge(callee: String?): Boolean {
            if (callee == null) {
                return false
            }

            val simple = simpleName(callee)
            return simple == "runBlocking" || simple == "runTest"
        }

        private fun isBlockingScheduler(dispatcher: String?): Boolean {
            if (dispatcher == null) {
                return false
            }

            if (dispatcher == INJECTED_DISPATCHER) {
                return true
            }

            val fq = dispatcher.removePrefix(EXT_PREFIX)
            return blockingSchedulers.any { token -> fq == token || fq.endsWith(".$token") }
        }

        private fun offloadedByChain(frame: Frame): Boolean {
            val hasSchedulerSwitch = frame.chained.any { entry ->
                !entry.startsWith("arg:") && simpleName(entry) in schedulerMethods
            }
            return hasSchedulerSwitch && frame.chained.any { entry ->
                entry.startsWith("arg:") && isBlockingScheduler(entry.removePrefix("arg:"))
            }
        }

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
            if (!callee.isAbstract) {
                return emptyList()
            }

            val implementations = program.overriders[callee.key].orEmpty().mapNotNull { program.decls[it] }
                .filter { !program.isTest(it) }
            val sole = implementations.singleOrNull()?.takeIf { !it.isAbstract }
            return listOfNotNull(sole?.key)
        }

        /** Blocking calls reachable from [start] through plain project functions, each with its call chain. */
        fun blockingFrom(start: List<Ref>, root: String): List<Hit> {
            val hits = ArrayList<Hit>()
            val seen = sortedSetOf(root)
            var layer = start.map { CallStep(it, emptyList()) }
            var depth = 0
            while (layer.isNotEmpty() && depth <= MAX_DEPTH) {
                val next = ArrayList<CallStep>()
                for (step in layer) {
                    expandCall(step, seen, hits, next)
                }

                layer = next
                depth++
            }

            return hits.distinctBy { it.blocking.pos }
        }

        private fun expandCall(
            step: CallStep,
            seen: MutableSet<String>,
            hits: MutableList<Hit>,
            next: MutableList<CallStep>,
        ) {
            val ref = step.ref
            if (ref.kind != RefKind.CALL) {
                return
            }

            if (ref.isExternal) {
                if ("blocking" in ref.flags) {
                    hits += Hit(step.chain, ref)
                }

                return
            }

            val callee = program.decls[ref.to] ?: return
            // A suspend callee is a root of its own and is reported there.
            if ("suspend" in callee.flags || !seen.add(ref.to)) {
                return
            }

            val bodies = listOf(ref.to) + soleImplementation(callee)
            for (inner in bodies.flatMap { program.outgoing[it].orEmpty() }) {
                if (context(inner) == Context.Body) {
                    next += CallStep(inner, step.chain + ref)
                }
            }
        }
    }

    private fun fixAdvice(blockingFq: String): String = when (blockingFq.substringAfterLast('.')) {
        "sleep" -> "use `delay(...)`, which suspends instead of blocking the thread"

        "runBlocking" ->
            "call the suspending code directly; " +
                "`runBlocking` inside a coroutine blocks the thread and can deadlock"

        else -> "wrap the blocking call in `withContext(Dispatchers.IO)`, or use a non-blocking equivalent"
    }

    private fun suspendFinding(program: Program, decl: Decl, hits: List<Hit>): Finding {
        val summary = describeBlockingHits(hits)
        val header = FindingHeader(
            key = decl.key,
            message = "suspend function `${program.displayName(decl)}` $summary",
            pos = decl.pos,
        )
        return buildFinding(program, header, hits)
    }

    private fun coroutineFinding(
        program: Program,
        decl: Decl,
        callee: String,
        ordinal: Int,
        hits: List<Hit>,
    ): Finding {
        val summary = describeBlockingHits(hits)
        val builder = simpleName(callee)
        val header = FindingHeader(
            key = "${decl.key}#coroutine:$callee:$ordinal",
            message = "coroutine body passed to `$builder` in `${program.displayName(decl)}` $summary",
            pos = hits.first().let { (it.chain.firstOrNull() ?: it.blocking).pos },
        )
        return buildFinding(program, header, hits)
    }

    private fun describeBlockingHits(hits: List<Hit>): String {
        val blockingNames = hits.map { it.blocking.externalFqName }.distinct()
        val shownNames = blockingNames.joinToString(", ") { "`$it`" }
        val how = if (hits.all { it.chain.isEmpty() }) "calls" else "reaches"
        val noun = if (blockingNames.size == 1) "function" else "functions"
        return "$how blocking $noun $shownNames"
    }

    private fun buildFinding(program: Program, header: FindingHeader, hits: List<Hit>): Finding {
        val evidence = ArrayList<String>()
        for (hit in hits.take(SHOWN_CALLS)) {
            if (hit.chain.isEmpty()) {
                evidence += "`${hit.blocking.externalFqName}` called at ${hit.blocking.pos}"
            } else {
                val steps = hit.chain.joinToString(" -> ") { ref ->
                    "`${program.decls[ref.to]?.let { program.displayName(it) } ?: ref.to}` (${ref.pos})"
                }
                evidence += "call chain: $steps -> `${hit.blocking.externalFqName}` at ${hit.blocking.pos}"
            }
        }

        if (hits.size > SHOWN_CALLS) {
            evidence += "and ${hits.size - SHOWN_CALLS} more blocking calls"
        }

        evidence += "no `withContext(Dispatchers.IO)`, `runInterruptible` or `flowOn` around these calls"
        val direct = hits.all { it.chain.isEmpty() }
        val advice = fixAdvice(hits.first().blocking.externalFqName)
        return Finding(
            rule = meta,
            key = header.key,
            message = header.message,
            pos = header.pos,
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
