package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.FqMatcher
import io.pfaulabs.deslop.jvm.model.MetaAnnotationMode
import io.pfaulabs.kotachi.semantic.AnnotationFact
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import java.util.TreeSet

internal fun Program.hasReflectiveSerializer(unitId: String): Boolean = reflectiveUnitCache.getOrPut(unitId) {
    val unit = units[unitId] ?: return@getOrPut false
    models.hasReflectiveSerializer(unit.externalArtifacts, unit.libraries)
}

internal fun Program.hasDiContainer(unitId: String): Boolean = diUnitCache.getOrPut(unitId) {
    val unit = units[unitId] ?: return@getOrPut false
    models.hasDiContainer(unit.externalArtifacts, unit.libraries)
}

internal fun Program.hasRuntimeProjectAnnotation(decl: Decl): Boolean =
    runtimeProjectAnnotations.isNotEmpty() && decl.annotationUses.any { it.fqName in runtimeProjectAnnotations }

/** True when [decl] carries a framework annotation from [LibraryModels] or a runtime-inspected project one. */
internal fun Program.hasFrameworkAnnotation(decl: Decl): Boolean =
    hasRuntimeProjectAnnotation(decl) || decl.annotationUses.any { matchesAnyModelAnnotation(it) }

/**
 * True when [decl], its enclosing type, or any supertype in its hierarchy carries an annotation
 * listed in `[reflection] proxy_type_annotations` (including meta-annotations).
 */
internal fun Program.hasProxyTypeAnnotation(decl: Decl): Boolean {
    val proxyAnnos = models.reflection().proxyTypeAnnotations()
    if (proxyAnnos.isEmpty()) {
        return false
    }

    if (hasAnyAnnotation(decl, proxyAnnos)) {
        return true
    }

    val owners = if (decl.isType) listOf(decl) else ancestors(decl).filter { it.isType }
    return owners.any { owner ->
        hasAnyAnnotation(owner, proxyAnnos) ||
            supertypeFqNames(owner).any { supFq ->
                declsByFqName[supFq].orEmpty().any { hasAnyAnnotation(it, proxyAnnos) }
            }
    }
}

internal fun Program.hasAnyAnnotation(decl: Decl, vararg matchers: FqMatcher): Boolean =
    decl.annotationUses.isNotEmpty() && matchers.any { matcher ->
        !matcher.isEmpty() && decl.annotationUses.any { annotationMatches(it, matcher::matches) }
    }

internal fun Program.hasAnyAnnotation(decl: Decl, vararg targetSets: Set<String>): Boolean =
    decl.annotationUses.isNotEmpty() && targetSets.any { targets ->
        targets.isNotEmpty() && decl.annotationUses.any { a -> annotationMatches(a) { it in targets } }
    }

internal inline fun Program.annotationMatches(annotation: AnnotationFact, matches: (String) -> Boolean): Boolean =
    matches(annotation.fqName) || metaAnnotationsOf(annotation).any(matches)

/**
 * Unrecognized non-inert annotations on [decl] that are not already modeled by [LibraryModels]
 * (excluding inert packages, telemetry, validation, and `proxy_type_annotations`).
 */
internal fun Program.customAnnotations(decl: Decl): List<String> {
    if (decl.annotationUses.isEmpty()) {
        return emptyList()
    }

    val found = TreeSet<String>()
    for (annotation in decl.annotationUses) {
        val fq = annotation.fqName
        val ignored = fq.isEmpty() || isInertAnnotationName(fq) ||
            fq in inertProjectAnnotations || fq in runtimeProjectAnnotations
        if (!ignored && !matchesAnyModelAnnotation(annotation)) {
            found += fq
        }
    }

    return found.toList()
}

internal fun Program.metaAnnotationsOf(annotation: AnnotationFact): Iterable<String> {
    val mode = models.metaAnnotationMode() ?: MetaAnnotationMode.ALL
    if (mode == MetaAnnotationMode.OFF) {
        return emptyList()
    }

    if (mode == MetaAnnotationMode.ALL) {
        return annotation.metaAnnotations
    }

    return projectMetaCache.getOrPut(annotation.fqName) {
        val startFq = annotation.fqName
        val visited = TreeSet<String>()
        val queue = ArrayDeque<String>()
        queue.addLast(startFq)
        while (queue.isNotEmpty()) {
            val decl = declsByFqName[queue.removeFirst()]?.firstOrNull { it.kind == DeclKind.ANNOTATION_CLASS }
            for (meta in decl?.annotationUses.orEmpty()) {
                val mfq = meta.fqName
                val isStd = mfq.startsWith("kotlin.annotation.") || mfq.startsWith("java.lang.annotation.")
                if (!isStd && mfq != startFq && visited.add(mfq)) {
                    queue.addLast(mfq)
                }
            }
        }

        visited
    }
}

internal fun Program.matchesAnyModelAnnotation(annotation: AnnotationFact): Boolean {
    val roots = models.roots()
    val reflection = models.reflection()
    val cfg = models.config()
    val bp = models.boilerplate()
    val annos = models.annotations()
    val matchers = listOf(
        roots.entryAnnotations(),
        roots.instantiatedAnnotations(),
        roots.bindingAnnotations(),
        reflection.serializerTypeAnnotations(),
        reflection.proxyTypeAnnotations(),
        annos.lifecycleAnnotations(),
    )
    val targetSets = listOf(
        cfg.annotations(),
        cfg.fieldAnnotations(),
        cfg.namedComponentAnnotations(),
        cfg.propertyRefAnnotations(),
        bp.entityAnnotations(),
        bp.beanAnnotations(),
        bp.fieldDiAnnotations(),
        models.test().mockAnnotations(),
    )
    return matchers.any { !it.isEmpty() && annotationMatches(annotation, it::matches) } ||
        targetSets.any { targets -> targets.isNotEmpty() && annotationMatches(annotation) { it in targets } }
}
