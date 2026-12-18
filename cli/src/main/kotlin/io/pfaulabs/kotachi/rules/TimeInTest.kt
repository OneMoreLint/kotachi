package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.EXT_PREFIX
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import io.pfaulabs.kotachi.semantic.UnitFacts
import java.util.TreeMap

/**
 * Unit tests that depend on the real clock: they sleep for real and then assert, or they
 * assert on a wall-clock reading or a measured duration (driven by declarative [LibraryModels]).
 * Such tests are slow, and flaky on a loaded CI machine.
 */
internal object TimeInTest : Rule {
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

    private const val MAX_ASSERTS = 3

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
            if (isSlowSuite(unit, decl)) {
                continue
            }

            findings += checkTestDecl(program, decl)
        }

        return findings
    }

    private fun isSlowSuite(unit: UnitFacts, decl: Decl): Boolean =
        SLOW_SUITES.containsMatchIn(unit.id.substringAfterLast('/')) ||
            SLOW_SUITES.containsMatchIn(decl.pos.file)

    private fun checkTestDecl(program: Program, decl: Decl): List<Finding> {
        val calls = program.outgoing[decl.key].orEmpty().filter { it.kind == RefKind.CALL }
        val asserts = calls.filter { isAssertion(it.to) }
        if (asserts.isEmpty()) {
            return emptyList()
        }

        val findings = ArrayList<Finding>()
        val seen = TreeMap<String, Int>()
        for (call in calls) {
            if (isRealSleep(program, call, decl)) {
                val key = "sleep|${call.to}"
                val ordinal = seen.getOrDefault(key, 0) + 1
                seen[key] = ordinal
                findings += sleepFinding(program, decl, call, ordinal, asserts)
            } else if ("wall-clock" in call.flags) {
                val assertion = assertionAround(call) ?: continue
                val key = "clock|${call.to}"
                val ordinal = seen.getOrDefault(key, 0) + 1
                seen[key] = ordinal
                findings += clockFinding(program, decl, call, ordinal, simpleName(assertion))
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
        if (!key.startsWith(EXT_PREFIX)) {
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
            (callee != null && callee.startsWith(EXT_PREFIX) && simpleName(callee) in WORKER_CALL_NAMES) ||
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

    private fun sleepFinding(program: Program, decl: Decl, call: Ref, ordinal: Int, asserts: List<Ref>): Finding {
        val name = program.displayName(decl)
        val callee = call.externalFqName
        val isDelay = simpleName(call.to) == "delay"
        val assertsAt = listed(asserts.sortedBy { it.pos }.map { it.pos.toString() }, MAX_ASSERTS)
        return Finding(
            rule = meta,
            key = "${decl.key}#sleep:$callee:$ordinal",
            message = "test code `$name` sleeps for real (`${shortCallee(callee)}`) and then asserts",
            pos = call.pos,
            evidence = listOf(
                "`$callee` at ${call.pos} waits on the wall clock" +
                    if (isDelay) ", outside `runTest`'s virtual time" else "",
                "assertions in `$name`: $assertsAt",
            ),
            fix = if (isDelay) {
                "run the test in `runTest { }`, where `delay` skips ahead in virtual time"
            } else {
                "wait for the condition itself (a latch, `join()`, a polling helper with a timeout), " +
                    "or move the code under test to virtual time"
            },
            legitIf = "the test measures real timing on purpose; " +
                "then move it to an integration-test source set or add `// kotachi-ignore[time-in-test]: <why>`",
        )
    }

    private fun clockFinding(program: Program, decl: Decl, call: Ref, ordinal: Int, assertion: String): Finding {
        val name = program.displayName(decl)
        val callee = call.externalFqName
        return Finding(
            rule = meta,
            key = "${decl.key}#clock:$callee:$ordinal",
            message = "test code `$name` asserts on the real clock (`${shortCallee(callee)}`)",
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

/** `Thread.sleep` for members, `delay` for top-level or package-less functions. */
private fun shortCallee(callee: String): String {
    val member = callee.substringAfterLast('.')
    val owner = callee.substringBeforeLast('.', "").substringAfterLast('.')
    return if (owner.firstOrNull()?.isUpperCase() == true) "$owner.$member" else member
}
