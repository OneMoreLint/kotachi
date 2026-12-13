package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.Stub

/**
 * A function production reaches whose whole body is a constant (`null`, `true`, `emptyList()`,
 * `Result.success(Unit)`, a constructor with literal arguments, or nothing), possibly after a log
 * line or a `delay`, under a comment that calls it a placeholder. Callers run on fake data and
 * nothing fails.
 */
object FakeImplementation : Rule {
    override val meta = RuleMeta(
        name = "fake-implementation",
        category = "Dead & hollow layers",
        profile = Profile.EXPERIMENTAL,
        severity = Severity.ERROR,
        summary = "Functions production reaches that only return a constant (or do nothing) " +
            "under a comment that calls them a placeholder.",
        fix = "implement the function, or make it fail loudly until it is implemented",
    )

    private val PLACEHOLDER = Regex(
        listOf(
            """\bin a (real|production|full|complete|proper)\b""",
            """\b(real|actual|proper|full) implementation\b""",
            """\bfor now\b""",
            """\bplaceholder\b""",
            """\bstub(bed)?\b""",
            """\bsimulat(e|ed|es|ing|ion)\b""",
            """\bmock(ed)?\b""",
            """\bdummy\b""",
            """\bfake\b""",
            """\bhard-?coded\b""",
            """\bnot (yet )?implemented\b""",
            """\bto be implemented\b""",
            """\bimplement (this|me|later)\b""",
            """\bTODO\b""",
            """\bFIXME\b""",
            """\bwould (normally|typically|usually)\b""",
            """\breplace (this |it )?with\b""",
            """\btemporar(y|ily)\b""",
        ).joinToString("|"),
        RegexOption.IGNORE_CASE,
    )

    /**
     * A class comment that calls the class's code unfinished. Narrower than [PLACEHOLDER]: a class
     * comment also describes the class's data ("events carry a fake signature", "simulated load").
     */
    private val CLASS_PLACEHOLDER = Regex(
        listOf(
            """\bin a (real|production|full|complete|proper)\b""",
            """\b(real|actual|proper|full) implementation\b""",
            """\bfor now\b""",
            """\bplaceholder\b""",
            """\bstub(bed)?\b""",
            """\bnot (yet )?implemented\b""",
            """\bto be implemented\b""",
            """\bimplement (this|me|later)\b""",
        ).joinToString("|"),
        RegexOption.IGNORE_CASE,
    )

    /** A comment that says the constant is the behavior. */
    private val ON_PURPOSE = Regex(
        listOf(
            "no-?op",
            "not needed",
            "nothing to do",
            "intentional(ly)?",
            "deliberate(ly)?",
            "on purpose",
            "by design",
            "not supported",
            "unsupported",
        ).joinToString("|", prefix = """\b(""", postfix = """)\b"""),
        RegexOption.IGNORE_CASE,
    )

    /** Classes whose methods are constants by design: test doubles, null objects, defaults. */
    private val STAND_IN_CLASS = Regex(
        """^(Fake|Mock|Stub|Dummy|Noop|NoOp|Null|Empty|Disabled|InMemory|Preview|Test)""" +
            """|(Fake|Mock|Stub|Noop|NoOp|Dummy)$""",
    )

    private val SKIP_FLAGS = setOf("open", "abstract", "expect", "actual", "external", "main")

    private const val MAX_QUOTE = 120

    override fun check(program: Program): List<Finding> {
        val live = UnwiredCode.productionLive(program)
        val findings = ArrayList<Finding>()
        for (stub in program.facts.stubs) {
            val decl = program.decls[stub.decl] ?: continue
            if (decl.key !in live || !isCandidate(program, decl)) {
                continue
            }

            if ((stub.comments + stub.classComments).any { ON_PURPOSE.containsMatchIn(it) }) {
                continue
            }

            val comment = stub.comments.firstOrNull { PLACEHOLDER.containsMatchIn(it) }
                ?: stub.classComments.firstOrNull { CLASS_PLACEHOLDER.containsMatchIn(it) }
                ?: continue
            findings += finding(program, decl, stub, comment)
        }

        return findings
    }

    private fun isCandidate(program: Program, decl: Decl): Boolean {
        if (decl.kind != DeclKind.FUN || decl.flags.any { it in SKIP_FLAGS }) {
            return false
        }

        if (program.isTest(decl) || program.isGenerated(decl)) {
            return false
        }

        if (decl.annotations.any { it.endsWith(".Preview") }) {
            return false
        }

        // A default body of an interface member is a fallback for implementations, not one itself.
        return program.ancestors(decl).none { owner ->
            owner.kind == DeclKind.INTERFACE || STAND_IN_CLASS.containsMatchIn(owner.name)
        }
    }

    private fun finding(program: Program, decl: Decl, stub: Stub, comment: String): Finding {
        val name = program.displayName(decl)
        val does = if (stub.returns.isEmpty()) "does nothing" else "returns `${stub.returns}`"
        val quote = if (comment.length > MAX_QUOTE) comment.take(MAX_QUOTE - 1) + "…" else comment
        val callers = program.incoming[decl.key].orEmpty().count { program.isUse(it) && !program.isTestRef(it) }
        val reached = when {
            callers > 0 -> "production code calls it (${plural(callers, "reference")})"
            decl.overrides.isNotEmpty() -> "production code reaches it through the member it overrides"
            else -> "production code reaches it"
        }

        return Finding(
            rule = meta,
            key = decl.key,
            message = "`$name` $does under a placeholder comment",
            pos = decl.pos,
            evidence = listOf(
                "the whole body ${if (stub.returns.isEmpty()) "is empty" else "returns `${stub.returns}`"}" +
                    " (at most after logging or waiting) at ${stub.pos}",
                "the comment says: \"$quote\"",
                reached,
            ),
            fix = "implement `${decl.name}`, or make it fail loudly (`TODO(\"…\")` or a thrown exception) " +
                "until it is implemented, so callers do not run on a fake result",
            legitIf = "the constant is the real behavior (a default or a no-op by design); " +
                "then reword the comment to say so, or add `// kotachi-ignore[fake-implementation]: <why>`",
        )
    }
}
