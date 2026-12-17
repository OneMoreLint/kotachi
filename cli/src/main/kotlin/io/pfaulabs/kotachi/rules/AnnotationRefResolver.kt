package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.MetaAnnotationMode
import io.pfaulabs.kotachi.semantic.AnnotationFact
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import java.util.HashMap // determinism: lookup only
import java.util.TreeSet

/**
 * Resolves reflective member references and SpEL expression references declared in annotation
 * string attributes (e.g. Resilience4j `fallbackMethod`, Spring `@Bean(initMethod)`, JUnit
 * `@MethodSource`, SpEL `@bean.method(...)`, `#root.target.*`, `T(pkg.Type).*`).
 */
internal object AnnotationRefResolver {
    fun enqueueMemberRefs(program: Program, decl: Decl, markRoot: (String) -> Unit) {
        val memberRefAttrs = program.models.roots().memberRefAttributes()
        if (memberRefAttrs.isEmpty() || decl.annotationUses.isEmpty()) {
            return
        }

        for (annotation in decl.annotationUses) {
            val attrs = matchingAttrNames(program, annotation, memberRefAttrs)
            if (attrs.isEmpty()) {
                continue
            }

            val resolvedNames = extractMatchedAttrValues(annotation, attrs)
            val defaultSameName = annotation.attrStrings.isEmpty() &&
                (annotation.simpleName == "MethodSource" || annotation.simpleName == "FieldSource")
            if (resolvedNames.isEmpty() && defaultSameName) {
                enqueueMemberRefTarget(program, decl, decl.name, markRoot)
                continue
            }

            for (raw in resolvedNames) {
                enqueueMemberRefTarget(program, decl, raw, markRoot)
            }
        }
    }

    fun enqueueExprRefs(
        program: Program,
        decl: Decl,
        cachedBeanTargets: Map<String, Set<String>>?,
        markRoot: (String) -> Unit,
    ): Map<String, Set<String>>? {
        val exprRefAttrs = program.models.roots().exprRefAttributes()
        if (exprRefAttrs.isEmpty() || decl.annotationUses.isEmpty()) {
            return cachedBeanTargets
        }

        var beanTargets = cachedBeanTargets
        for (annotation in decl.annotationUses) {
            val attrs = matchingAttrNames(program, annotation, exprRefAttrs)
            if (attrs.isEmpty()) {
                continue
            }

            for (expr in extractMatchedAttrValues(annotation, attrs)) {
                beanTargets = enqueueExprRefTargets(program, decl, expr, beanTargets, markRoot)
            }
        }

        return beanTargets
    }
}

private val EXPR_BEAN_MEMBER = Regex(
    """(?<![A-Za-z0-9_$.])@([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\.([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(\()?""",
)
private val EXPR_SELF_MEMBER = Regex(
    """(?:#root\.target|#this)\.([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(\()?""",
)
private val EXPR_TYPE_MEMBER = Regex(
    """\bT\(\s*([A-Za-z_${'$'}][A-Za-z0-9_${'$'}.]*)\s*\)\.([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(\()?""",
)
private val SIMPLE_IDENT = Regex("""^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*$""")

private fun buildBeanTargetsByName(program: Program): Map<String, Set<String>> {
    val byName = HashMap<String, MutableSet<String>>() // determinism: lookup only
    for (decl in program.decls.values) {
        if (decl.annotationUses.isEmpty()) {
            continue
        }

        when {
            decl.kind in TYPE_KINDS -> {
                val twoCaps = decl.name.length > 1 && decl.name[0].isUpperCase() && decl.name[1].isUpperCase()
                val defaultName = if (twoCaps) decl.name else decl.name.replaceFirstChar { it.lowercase() }
                registerBeanTarget(program, decl, decl.fqName, defaultName, byName)
            }

            decl.kind == DeclKind.FUN -> {
                val retFq = decl.returnType?.removeSuffix("?")?.substringBefore('<').orEmpty()
                if (retFq.isNotEmpty() && retFq != "kotlin.Unit") {
                    registerBeanTarget(program, decl, retFq, decl.name, byName)
                }
            }
        }
    }

    return byName
}

private fun registerBeanTarget(
    program: Program,
    decl: Decl,
    targetFq: String,
    defaultName: String,
    byName: MutableMap<String, MutableSet<String>>,
) {
    val roots = program.models.roots()
    val entries = roots.entryAnnotations()
    val instantiated = roots.instantiatedAnnotations()
    val includeInstantiated = decl.kind in TYPE_KINDS
    val matched = decl.annotationUses.filter { annotation ->
        (includeInstantiated && program.annotationMatchesAny(annotation, instantiated)) ||
            program.annotationMatchesAny(annotation, entries)
    }
    if (matched.isEmpty()) {
        return
    }

    val explicitNames = matched.flatMap { annotation ->
        listOf("value", "name").flatMap { annotation.attrStrings[it].orEmpty() }
    }.filter { SIMPLE_IDENT.matches(it) }
    if (explicitNames.isNotEmpty()) {
        explicitNames.forEach { byName.getOrPut(it) { TreeSet() }.add(targetFq) }
    } else if (defaultName.isNotEmpty()) {
        byName.getOrPut(defaultName) { TreeSet() }.add(targetFq)
    }
}

private fun matchingAttrNames(
    program: Program,
    annotation: AnnotationFact,
    attrSpecs: Map<String, Set<String>>,
): Set<String> {
    attrSpecs[annotation.fqName]?.let { return it }
    attrSpecs[annotation.simpleName]?.let { return it }
    if (program.models.metaAnnotationMode() == MetaAnnotationMode.OFF) {
        return emptySet()
    }

    val metas = if (program.models.metaAnnotationMode() == MetaAnnotationMode.ALL) {
        annotation.metaAnnotations
    } else {
        program.projectMetaClosure(annotation.fqName)
    }
    for (meta in metas) {
        attrSpecs[meta]?.let { return it }
    }

    return emptySet()
}

private fun extractMatchedAttrValues(annotation: AnnotationFact, attrs: Set<String>): List<String> =
    if ("*" in attrs) annotation.allStringArgs() else attrs.flatMap { annotation.attrStrings[it].orEmpty() }

private fun enqueueMemberRefTarget(program: Program, source: Decl, rawRef: String, markRoot: (String) -> Unit) {
    if (rawRef.isBlank()) {
        return
    }

    var cleaned = rawRef.trim()
    val paren = cleaned.indexOf('(')
    if (paren > 0) {
        cleaned = cleaned.substring(0, paren).trim()
    }

    val hash = cleaned.indexOf('#')
    if (hash > 0 && hash < cleaned.length - 1) {
        val targetOwnerFq = cleaned.substring(0, hash).replace('$', '.').trim()
        val memberName = cleaned.substring(hash + 1).trim()
        enqueueExprMemberByFq(program, targetOwnerFq, memberName, isCall = true, markRoot)
        return
    }

    enqueueOnEnclosingOwners(program, source, cleaned, isCall = true, markRoot)
    source.returnType?.removeSuffix("?")?.substringBefore('<')?.takeIf { it.isNotEmpty() }?.let { retFq ->
        enqueueExprMemberByFq(program, retFq, cleaned, isCall = true, markRoot)
    }
}

private fun enqueueExprRefTargets(
    program: Program,
    source: Decl,
    expr: String,
    cachedBeanTargets: Map<String, Set<String>>?,
    markRoot: (String) -> Unit,
): Map<String, Set<String>>? {
    if (expr.isBlank()) {
        return cachedBeanTargets
    }

    var beanTargets = cachedBeanTargets
    if ('@' in expr) {
        for (match in EXPR_BEAN_MEMBER.findAll(expr)) {
            if (beanTargets == null) {
                beanTargets = buildBeanTargetsByName(program)
            }

            val beanName = match.groupValues[1]
            val memberName = match.groupValues[2]
            val isCall = match.groupValues[3].isNotEmpty()
            for (ownerFq in beanTargets[beanName].orEmpty()) {
                enqueueExprMemberByFq(program, ownerFq, memberName, isCall, markRoot)
            }
        }
    }

    if ('#' in expr) {
        for (match in EXPR_SELF_MEMBER.findAll(expr)) {
            val memberName = match.groupValues[1]
            val isCall = match.groupValues[2].isNotEmpty()
            enqueueOnEnclosingOwners(program, source, memberName, isCall, markRoot)
        }
    }

    if ("T(" in expr) {
        for (match in EXPR_TYPE_MEMBER.findAll(expr)) {
            val targetOwnerFq = match.groupValues[1].replace('$', '.')
            val memberName = match.groupValues[2]
            val isCall = match.groupValues[3].isNotEmpty()
            enqueueExprMemberByFq(program, targetOwnerFq, memberName, isCall, markRoot)
        }
    }

    return beanTargets
}

private fun enqueueOnEnclosingOwners(
    program: Program,
    source: Decl,
    memberName: String,
    isCall: Boolean,
    markRoot: (String) -> Unit,
) {
    val owners = if (source.kind in TYPE_KINDS) {
        listOf(source) + program.ancestors(source)
    } else {
        program.ancestors(source)
    }
    for (owner in owners) {
        if (owner.kind in TYPE_KINDS) {
            enqueueExprMember(program, owner, memberName, isCall, markRoot)
        }
    }
}

private fun enqueueExprMemberByFq(
    program: Program,
    ownerFq: String,
    memberName: String,
    isCall: Boolean,
    markRoot: (String) -> Unit,
) {
    for (owner in program.declsByFqName[ownerFq].orEmpty()) {
        if (owner.kind in TYPE_KINDS) {
            enqueueExprMember(program, owner, memberName, isCall, markRoot)
        }
    }
}

private fun enqueueExprMember(
    program: Program,
    owner: Decl,
    memberName: String,
    isCall: Boolean,
    markRoot: (String) -> Unit,
) {
    if (memberName.isEmpty()) {
        return
    }

    val names = if (isCall) {
        setOf(memberName)
    } else {
        val cap = memberName.replaceFirstChar { it.uppercase() }
        setOf(memberName, "get$cap", "is$cap")
    }
    val ownerDecls = ArrayList<Decl>()
    ownerDecls += owner
    for (supFq in program.supertypeFqNames(owner)) {
        ownerDecls += program.declsByFqName[supFq].orEmpty().filter { it.kind in TYPE_KINDS }
    }

    for (candidateOwner in ownerDecls) {
        ownerAndCompanionMembers(program, candidateOwner)
            .filter { (it.kind == DeclKind.FUN || it.kind == DeclKind.PROPERTY) && it.name in names }
            .forEach { markRoot(it.key) }
    }
}

private fun ownerAndCompanionMembers(program: Program, owner: Decl): List<Decl> {
    val result = ArrayList<Decl>()
    for (childKey in program.children[owner.key].orEmpty()) {
        val member = program.decls[childKey] ?: continue
        result += member
        if (member.kind == DeclKind.COMPANION) {
            for (compChildKey in program.children[member.key].orEmpty()) {
                program.decls[compChildKey]?.let { result += it }
            }
        }
    }

    return result
}
