package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Pos
import io.github.onemorelint.kotachi.semantic.Ref
import io.github.onemorelint.kotachi.semantic.RefKind
import java.util.TreeMap
import java.util.TreeSet

/**
 * Packages of one source set that depend on each other in a cycle, through declarations
 * (imports alone do not count). Gradle already forbids cycles between modules, so within a
 * module the package is the unit whose layering can rot.
 */
object PackageCycle : Rule {
    private const val SHOWN_EDGES = 6

    override val meta = RuleMeta(
        name = "package-cycle",
        category = "Architecture",
        profile = Profile.ARCHITECTURE,
        severity = Severity.WARNING,
        summary = "Packages of one source set that use each other's declarations in a cycle.",
        fix = "move what both packages need into a package they both depend on, or merge the packages",
    )

    override fun check(program: Program): List<Finding> {
        val findings = ArrayList<Finding>()
        // unit -> package -> package -> the first reference that makes the edge
        val edges = TreeMap<String, TreeMap<String, TreeMap<String, Ref>>>()
        for (ref in program.facts.refs) {
            if (ref.kind == RefKind.IMPORT || ref.from == null || program.isTestRef(ref) || "generated" in ref.flags) {
                continue
            }

            val from = program.decls[ref.from] ?: continue
            val to = program.decls[ref.to] ?: continue
            if (from.unit != to.unit || program.isTest(from)) {
                continue
            }

            val a = program.files[from.pos.file]?.packageName ?: continue
            val b = program.files[to.pos.file]?.packageName ?: continue
            if (a == b) {
                continue
            }

            edges.getOrPut(from.unit) { TreeMap() }.getOrPut(a) { TreeMap() }.merge(b, ref) { old, new ->
                minOf(old, new)
            }
        }

        for ((unit, graph) in edges) {
            for (component in stronglyConnected(graph)) {
                if (component.size < 2) {
                    continue
                }

                val inside = component.toSortedSet()
                val shown = inside
                    .flatMap { a ->
                        graph[a].orEmpty().filterKeys { it in inside }.map { (b, ref) -> Triple(a, b, ref) }
                    }
                    .sortedBy { it.third.pos }
                val first = shown.first()
                val edgeLines = shown.take(SHOWN_EDGES).map { (a, b, ref) ->
                    val target = program.decls[ref.to]?.fqName ?: ref.to.substringAfterLast('|')
                    "`$a` -> `$b`: `$target` used at ${ref.pos}"
                }
                val hidden = shown.size - SHOWN_EDGES
                val more = if (hidden > 0) listOf("and $hidden more edges") else emptyList()
                findings += Finding(
                    rule = meta,
                    key = "cycle|$unit|${inside.joinToString(",")}",
                    message = "packages ${inside.joinToString(", ") { "`$it`" }} depend on each other in a cycle",
                    pos = first.third.pos,
                    evidence = edgeLines + more,
                    fix = meta.fix,
                    legitIf = "the packages are one component split across subpackages on purpose; " +
                        "then add `// kotachi-ignore[package-cycle]: <why>` above line ${first.third.pos.line} " +
                        "of `${first.third.pos.file}`",
                )
            }
        }

        return findings
    }

    /** Tarjan's algorithm over sorted maps: components come out in a fixed order. */
    private fun stronglyConnected(graph: Map<String, Map<String, Ref>>): List<List<String>> {
        val nodes = TreeSet<String>().apply {
            addAll(graph.keys)
            graph.values.forEach { addAll(it.keys) }
        }
        val index = TreeMap<String, Int>()
        val low = TreeMap<String, Int>()
        val stack = ArrayDeque<String>()
        val onStack = TreeSet<String>()
        val result = ArrayList<List<String>>()
        var counter = 0

        fun visit(node: String) {
            index[node] = counter
            low[node] = counter
            counter++
            stack.addLast(node)
            onStack += node
            for (next in graph[node].orEmpty().keys) {
                if (next !in index) {
                    visit(next)
                    low[node] = minOf(low.getValue(node), low.getValue(next))
                } else if (next in onStack) {
                    low[node] = minOf(low.getValue(node), index.getValue(next))
                }
            }

            if (low[node] == index[node]) {
                val component = ArrayList<String>()
                do {
                    val top = stack.removeLast()
                    onStack -= top
                    component += top
                } while (top != node)
                result += component.sorted()
            }
        }

        for (node in nodes) {
            if (node !in index) {
                visit(node)
            }
        }

        return result.sortedBy { it.first() }
    }
}

/** Production Kotlin files with more lines of code than a reader can hold. */
object LongFile : Rule {
    const val LIMIT = 800

    override val meta = RuleMeta(
        name = "long-file",
        category = "Architecture",
        profile = Profile.ARCHITECTURE,
        severity = Severity.WARNING,
        summary = "Production Kotlin files with more than $LIMIT lines of code " +
            "(blank and comment-only lines not counted).",
        fix = "split the file along the responsibilities it mixes",
    )

    override fun check(program: Program): List<Finding> = program.files.values
        .filter { it.codeLines > LIMIT && !it.isGenerated && program.units[it.unit]?.isTest == false }
        .map { file ->
            val decls = program.decls.values.filter { it.pos.file == file.path && it.parent == null }
            Finding(
                rule = meta,
                key = "file|${file.path}",
                message = "`${file.path.substringAfterLast('/')}` has ${file.codeLines} lines of code (limit $LIMIT)",
                pos = Pos(file.path, 1, 1, 1, 1),
                evidence = listOf("${plural(decls.size, "top-level declaration")} in this file"),
                fix = meta.fix,
                legitIf = "the file is one cohesive unit (a parser, a table of data); " +
                    "then add `// kotachi-ignore-file[long-file]: <why>`",
            )
        }
}

/**
 * Directories that hold too many production Kotlin files directly: a flat pile instead of
 * packages. Only files count, so directories that group modules (a monorepo root) never do.
 */
object WideDirectory : Rule {
    private const val SHOWN_FILES = 5

    const val LIMIT = 30

    override val meta = RuleMeta(
        name = "wide-directory",
        category = "Architecture",
        profile = Profile.ARCHITECTURE,
        severity = Severity.WARNING,
        summary = "Directories with more than $LIMIT production Kotlin files directly inside " +
            "(directories of modules never count).",
        fix = "group the files into subpackages by the feature or layer they belong to",
    )

    override fun check(program: Program): List<Finding> {
        val byDirectory = TreeMap<String, MutableList<String>>()
        for (file in program.files.values) {
            if (file.isGenerated || program.units[file.unit]?.isTest != false) {
                continue
            }

            byDirectory.getOrPut(file.path.substringBeforeLast('/', "")) { ArrayList() } += file.path
        }

        return byDirectory.filter { it.value.size > LIMIT }.map { (directory, files) ->
            val sorted = files.sorted()
            val shown = listed(sorted.map { it.substringAfterLast('/') }, SHOWN_FILES)
            Finding(
                rule = meta,
                key = "dir|$directory",
                message = "`$directory` holds ${files.size} Kotlin files directly (limit $LIMIT)",
                pos = Pos(sorted.first(), 1, 1, 1, 1),
                evidence = listOf("files: $shown"),
                fix = meta.fix,
                legitIf = "the files are interchangeable instances of one kind (one class per SQL dialect); " +
                    "then add `// kotachi-ignore-file[wide-directory]: <why>` to a file in `$directory`",
            )
        }
    }
}
