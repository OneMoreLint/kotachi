package io.pfaulabs.kotachi.rules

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
internal class AnnotationRefResolver(private val program: Program) {
    private val beanTargetsByName: Map<String, Set<String>> by lazy {
        val byName = HashMap<String, MutableSet<String>>() // determinism: lookup only
        for (decl in program.decls.values) {
            if (decl.annotationUses.isEmpty()) {
                continue
            }

            when {
                decl.isType -> {
                    val twoCaps = decl.name.length > 1 && decl.name[0].isUpperCase() && decl.name[1].isUpperCase()
                    val defaultName = if (twoCaps) decl.name else decl.name.replaceFirstChar { it.lowercase() }
                    registerBeanTarget(decl, decl.fqName, defaultName, byName)
                }

                decl.kind == DeclKind.FUN -> {
                    val retFq = decl.returnType?.rawTypeFqName().orEmpty()
                    if (retFq.isNotEmpty() && retFq != "kotlin.Unit") {
                        registerBeanTarget(decl, retFq, decl.name, byName)
                    }
                }
            }
        }

        byName
    }

    fun enqueueMemberRefs(decl: Decl, mark: (String) -> Unit) {
        val memberRefAttrs = program.models.roots().memberRefAttributes()
        if (memberRefAttrs.isEmpty() || decl.annotationUses.isEmpty()) {
            return
        }

        for (annotation in decl.annotationUses) {
            val attrs = matchingAttrNames(annotation, memberRefAttrs)
            if (attrs.isEmpty()) {
                continue
            }

            val resolvedNames = extractMatchedAttrValues(annotation, attrs)
            val defaultSameName = annotation.attrStrings.isEmpty() &&
                (annotation.simpleName == "MethodSource" || annotation.simpleName == "FieldSource")
            if (resolvedNames.isEmpty() && defaultSameName) {
                enqueueMemberRefTarget(decl, decl.name, mark)
                continue
            }

            for (raw in resolvedNames) {
                enqueueMemberRefTarget(decl, raw, mark)
            }
        }
    }

    fun enqueueExprRefs(decl: Decl, mark: (String) -> Unit) {
        val exprRefAttrs = program.models.roots().exprRefAttributes()
        if (exprRefAttrs.isEmpty() || decl.annotationUses.isEmpty()) {
            return
        }

        for (annotation in decl.annotationUses) {
            val attrs = matchingAttrNames(annotation, exprRefAttrs)
            if (attrs.isEmpty()) {
                continue
            }

            for (expr in extractMatchedAttrValues(annotation, attrs)) {
                enqueueExprRefTargets(decl, expr, mark)
            }
        }
    }

    private fun registerBeanTarget(
        decl: Decl,
        targetFq: String,
        defaultName: String,
        byName: MutableMap<String, MutableSet<String>>,
    ) {
        val roots = program.models.roots()
        val entries = roots.entryAnnotations()
        val instantiated = roots.instantiatedAnnotations()
        val matched = decl.annotationUses.filter { annotation ->
            (decl.isType && program.annotationMatches(annotation, instantiated::matches)) ||
                program.annotationMatches(annotation, entries::matches)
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

    private fun matchingAttrNames(annotation: AnnotationFact, attrSpecs: Map<String, Set<String>>): Set<String> {
        attrSpecs[annotation.fqName]?.let { return it }
        attrSpecs[annotation.simpleName]?.let { return it }
        for (meta in program.metaAnnotationsOf(annotation)) {
            attrSpecs[meta]?.let { return it }
        }

        return emptySet()
    }

    private fun enqueueMemberRefTarget(source: Decl, rawRef: String, mark: (String) -> Unit) {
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
            enqueueExprMemberByFq(targetOwnerFq, memberName, isCall = true, mark)
            return
        }

        enqueueOnEnclosingOwners(source, cleaned, isCall = true, mark)
        source.returnType?.rawTypeFqName()?.takeIf { it.isNotEmpty() }?.let { retFq ->
            enqueueExprMemberByFq(retFq, cleaned, isCall = true, mark)
        }
    }

    private fun enqueueExprRefTargets(source: Decl, expr: String, mark: (String) -> Unit) {
        if (expr.isBlank()) {
            return
        }

        if ('@' in expr) {
            for (match in EXPR_BEAN_MEMBER.findAll(expr)) {
                val beanName = match.groupValues[1]
                val memberName = match.groupValues[2]
                val isCall = match.groupValues[3].isNotEmpty()
                for (ownerFq in beanTargetsByName[beanName].orEmpty()) {
                    enqueueExprMemberByFq(ownerFq, memberName, isCall, mark)
                }
            }
        }

        if ('#' in expr) {
            for (match in EXPR_SELF_MEMBER.findAll(expr)) {
                val memberName = match.groupValues[1]
                val isCall = match.groupValues[2].isNotEmpty()
                enqueueOnEnclosingOwners(source, memberName, isCall, mark)
            }
        }

        if ("T(" in expr) {
            for (match in EXPR_TYPE_MEMBER.findAll(expr)) {
                val targetOwnerFq = match.groupValues[1].replace('$', '.')
                val memberName = match.groupValues[2]
                val isCall = match.groupValues[3].isNotEmpty()
                enqueueExprMemberByFq(targetOwnerFq, memberName, isCall, mark)
            }
        }
    }

    private fun enqueueOnEnclosingOwners(source: Decl, memberName: String, isCall: Boolean, mark: (String) -> Unit) {
        if (source.isType) {
            enqueueExprMember(source, memberName, isCall, mark)
        }

        for (owner in program.ancestors(source)) {
            if (owner.isType) {
                enqueueExprMember(owner, memberName, isCall, mark)
            }
        }
    }

    private fun enqueueExprMemberByFq(ownerFq: String, memberName: String, isCall: Boolean, mark: (String) -> Unit) {
        for (owner in program.declsByFqName[ownerFq].orEmpty()) {
            if (owner.isType) {
                enqueueExprMember(owner, memberName, isCall, mark)
            }
        }
    }

    private fun enqueueExprMember(owner: Decl, memberName: String, isCall: Boolean, mark: (String) -> Unit) {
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
            ownerDecls += program.declsByFqName[supFq].orEmpty().filter { it.isType }
        }

        for (candidateOwner in ownerDecls) {
            ownerAndCompanionMembers(candidateOwner)
                .filter { (it.kind == DeclKind.FUN || it.kind == DeclKind.PROPERTY) && it.name in names }
                .forEach { mark(it.key) }
        }
    }

    private fun ownerAndCompanionMembers(owner: Decl): List<Decl> {
        val result = ArrayList<Decl>()
        for (member in program.childDecls(owner.key)) {
            result += member
            if (member.kind == DeclKind.COMPANION) {
                result += program.childDecls(member.key)
            }
        }

        return result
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

private fun extractMatchedAttrValues(annotation: AnnotationFact, attrs: Set<String>): List<String> =
    if ("*" in attrs) annotation.allStringArgs() else attrs.flatMap { annotation.attrStrings[it].orEmpty() }
