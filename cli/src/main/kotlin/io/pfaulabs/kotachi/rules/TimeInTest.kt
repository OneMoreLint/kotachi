package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import java.util.TreeMap

/**
 * Unit tests that depend on the real clock: they sleep for real and then assert, or they
 * assert on a wall-clock reading or a measured duration (driven by declarative [LibraryModels]).
 * Such tests are slow, and flaky on a loaded CI machine.
 */
object TimeInTest : Rule {
    override val meta = RuleMeta(
        name = "time-in-test",
        category = "Tests",
        // 33 of 52 labeled corpus findings were true (0.63): tests that wait for a database or
        // file-system clock to tick are indistinguishable from flaky waits in the facts kotachi has.
        profile = Profile.EXPERIMENTAL,
        severity = Severity.WARNING,
        summary = "Unit tests that sleep for real and then assert, " +
            "or assert on a wall-clock reading or a measured duration.",
        fix = "use virtual time (`runTest` with `delay`, a `TestTimeSource`, an injected `Clock`) " +
            "or wait for the condition itself",
    )

    private val WORKER_CALL_NAMES = setOf(
        "launch",
        "async",
        "thread",
        "Thread",
        "execute",
        "submit",
        "runAsync",
        "supplyAsync",
    )

    private val ASSERTION_NAMES = setOf("expectThat", "expect", "verify", "coVerify", "fail")

    /** Source sets and paths of tests that exercise real time on purpose. */
    private val SLOW_SUITES =
        Regex("""(?i)(integration|functional|e2e|acceptance|system|perf|benchmark|load|stress|soak|smoke)""")

    override fun check(program: Program): List<Finding> {
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (!program.isTest(decl) || program.isGenerated(decl)) {
                continue
            }

            val unit = program.units[decl.unit] ?: continue
            if (SLOW_SUITES.containsMatchIn(unit.id.substringAfterLast('/')) ||
                SLOW_SUITES.containsMatchIn(decl.pos.file)
            ) {
                continue
            }

            val calls = program.outgoing[decl.key].orEmpty().filter { it.kind == RefKind.CALL }
            val asserts = calls.filter { isAssertion(it.to) }
            if (asserts.isEmpty()) {
                continue
            }

            val seen = TreeMap<String, Int>()
            for (call in calls) {
                val what = when {
                    isRealSleep(program, call, decl) -> "sleep"
                    "wall-clock" in call.flags && assertionAround(call) != null -> "clock"
                    else -> continue
                }
                val ordinal = seen.getOrDefault("$what|${call.to}", 0) + 1
                seen["$what|${call.to}"] = ordinal
                findings += finding(program, decl, call, what, ordinal, asserts)
            }
        }

        return findings
    }

    /** A sleep the test itself waits on, in real time, outside a polling loop. */
    private fun isRealSleep(program: Program, call: Ref, decl: Decl): Boolean =
        "sleep" in call.flags && "polling" !in call.flags && onTestPath(program, call) && realTime(call, decl)

    /**
     * The assertion a clock reading flows into: as its argument, nested in another call there
     * (`assertThat(Duration.ofNanos(System.nanoTime() - start))`), or along a fluent chain
     * (`assertThat(expires).isAfter(Instant.now())`).
     */
    private fun assertionAround(call: Ref): String? =
        call.argOf?.takeIf(::isAssertion) ?: call.flowsInto.firstOrNull(::isAssertion)

    /** Assertion functions of kotlin.test, JUnit, AssertJ, Hamcrest, Truth, Kotest, Strikt and MockK. */
    private fun isAssertion(key: String): Boolean {
        if (!key.startsWith("ext|")) {
            return false
        }

        val name = key.substringAfterLast('.')
        return name.startsWith("assert") || name.startsWith("should") || name in ASSERTION_NAMES
    }

    /**
     * The sleep holds up the test itself. It does not when it runs in a concurrent worker the
     * test starts (`launch { }`, `thread { }`, `Thread { }`, an executor task) or in a callback handed to the
     * code under test (`connect(getNewConnection = { … })`, an object literal): there it
     * simulates slow work.
     */
    private fun onTestPath(program: Program, call: Ref): Boolean = call.frames.none { frame ->
        val callee = frame.callee
        frame.kind == "object" ||
            (callee != null && callee.startsWith("ext|") && simpleName(callee) in WORKER_CALL_NAMES) ||
            callee?.let { program.decls[it] }?.let { !program.isTest(it) } == true
    }

    /** A sleep is real unless it is a coroutine `delay` under `runTest`'s virtual clock. */
    private fun realTime(call: Ref, decl: Decl): Boolean {
        if (simpleName(call.to) != "delay") {
            return true
        }

        for (frame in call.frames) {
            val calleeName = frame.callee?.let(::simpleName)
            val dispatcher = frame.dispatcher
            when {
                calleeName == "runTest" -> return false
                calleeName == "runBlocking" -> return true
                dispatcher != null && !dispatcher.contains("Test", ignoreCase = true) -> return true
            }
        }

        // A suspend helper's clock is its caller's, usually runTest's.
        return "suspend" !in decl.flags
    }

    private fun finding(
        program: Program,
        decl: Decl,
        call: Ref,
        what: String,
        ordinal: Int,
        asserts: List<Ref>,
    ): Finding {
        val name = program.displayName(decl)
        val callee = call.to.removePrefix("ext|")
        // `Thread.sleep` for members, `delay` for top-level functions.
        val shortCallee = callee.split('.').takeLast(2).let { (owner, member) ->
            if (owner.first().isUpperCase()) "$owner.$member" else member
        }
        val assertsAt = listed(asserts.sortedBy { it.pos }.map { it.pos.toString() }, 3)
        return if (what == "sleep") {
            Finding(
                rule = meta,
                key = "${decl.key}#sleep:$callee:$ordinal",
                message = "test code `$name` sleeps for real (`$shortCallee`) and then asserts",
                pos = call.pos,
                evidence = listOf(
                    "`$callee` at ${call.pos} waits on the wall clock" +
                        if (callee.endsWith("delay")) ", outside `runTest`'s virtual time" else "",
                    "assertions in `$name`: $assertsAt",
                ),
                fix = if (callee.endsWith("delay")) {
                    "run the test in `runTest { }`, where `delay` skips ahead in virtual time"
                } else {
                    "wait for the condition itself (a latch, `join()`, a polling helper with a timeout), " +
                        "or move the code under test to virtual time"
                },
                legitIf = "the test measures real timing on purpose; " +
                    "then move it to an integration-test source set or add `// kotachi-ignore[time-in-test]: <why>`",
            )
        } else {
            val assertion = simpleName(checkNotNull(assertionAround(call)))
            Finding(
                rule = meta,
                key = "${decl.key}#clock:$callee:$ordinal",
                message = "test code `$name` asserts on the real clock (`$shortCallee`)",
                pos = call.pos,
                evidence = listOf(
                    "`$callee` at ${call.pos} is read inside the assertion `$assertion`",
                    "the reading depends on when and how fast the test runs",
                ),
                fix = "inject a `Clock` or `TimeSource` into the code under test " +
                    "and use a fixed or test one (`TestTimeSource`, `Clock.fixed`)",
                legitIf = "the test checks real elapsed time on purpose; " +
                    "then move it to a performance suite or add `// kotachi-ignore[time-in-test]: <why>`",
            )
        }
    }
}
