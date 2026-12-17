package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.FqMatcher
import io.pfaulabs.deslop.jvm.model.MetaAnnotationMode
import io.pfaulabs.kotachi.semantic.AnnotationFact
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.Param
import java.util.TreeSet

fun Program.isInertAnnotationName(fqName: String): Boolean {
    val annos = models.annotations()
    if (annos.lifecycleAnnotations().matches(fqName)) {
        return false
    }

    return annos.inertAnnotations().matches(fqName) || annos.inertPackages().matches(fqName)
}

fun Program.hasMatchingAnnotation(decl: Decl, matcher: FqMatcher): Boolean =
    !matcher.isEmpty() && decl.annotationUses.any { annotationMatchesAny(it, matcher) }

fun Program.hasMatchingAnnotation(decl: Decl, targets: Set<String>): Boolean =
    targets.isNotEmpty() && decl.annotationUses.any { annotationMatchesAny(it, targets) }

fun Program.annotationMatchesAny(annotation: AnnotationFact, matcher: FqMatcher): Boolean =
    matcher.matches(annotation.fqName) || matchesMeta(annotation) { matcher.matches(it) }

fun Program.annotationMatchesAny(annotation: AnnotationFact, targets: Set<String>): Boolean =
    annotation.fqName in targets || matchesMeta(annotation) { it in targets }

fun Program.hasMatchingParamAnnotation(param: Param, targets: Set<String>): Boolean =
    targets.isNotEmpty() && param.annotationUses.any { annotationMatchesAny(it, targets) }

/**
 * Unrecognized non-inert annotations on [decl] that are not already modeled by [LibraryModels]
 * (excluding inert packages, telemetry, validation, and `proxy_type_annotations`).
 */
fun Program.customAnnotations(decl: Decl): List<String> {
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

internal fun Program.hasKnownModelAnnotation(decl: Decl): Boolean =
    decl.annotationUses.any { matchesAnyModelAnnotation(it) }

internal fun Program.projectMetaClosure(startFq: String): Set<String> = projectMetaCache.getOrPut(startFq) {
    val startDecl = declsByFqName[startFq]?.firstOrNull { it.kind == DeclKind.ANNOTATION_CLASS }
    if (startDecl == null || startDecl.annotationUses.isEmpty()) {
        return@getOrPut setOf(startFq)
    }

    val visited = TreeSet<String>()
    val queue = ArrayDeque<String>()
    visited += startFq
    queue.addLast(startFq)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        val decl = declsByFqName[cur]?.firstOrNull { it.kind == DeclKind.ANNOTATION_CLASS } ?: continue
        for (meta in decl.annotationUses) {
            val mfq = meta.fqName
            if (!mfq.startsWith("kotlin.annotation.") && !mfq.startsWith("java.lang.annotation.") &&
                visited.add(mfq)
            ) {
                queue.addLast(mfq)
            }
        }
    }

    visited
}

private fun Program.matchesMeta(annotation: AnnotationFact, predicate: (String) -> Boolean): Boolean =
    when (models.metaAnnotationMode() ?: MetaAnnotationMode.ALL) {
        MetaAnnotationMode.OFF -> false

        MetaAnnotationMode.ALL -> annotation.metaAnnotations.any(predicate)

        MetaAnnotationMode.PROJECT -> projectMetaClosure(annotation.fqName).any {
            it != annotation.fqName && predicate(it)
        }
    }

private fun Program.matchesAnyModelAnnotation(a: AnnotationFact): Boolean {
    val roots = models.roots()
    val reflection = models.reflection()
    val cfg = models.config()
    val bp = models.boilerplate()
    val annos = models.annotations()
    return annotationMatchesAny(a, roots.entryAnnotations()) ||
        annotationMatchesAny(a, roots.instantiatedAnnotations()) ||
        annotationMatchesAny(a, roots.bindingAnnotations()) ||
        annotationMatchesAny(a, reflection.serializerTypeAnnotations()) ||
        annotationMatchesAny(a, reflection.proxyTypeAnnotations()) ||
        annotationMatchesAny(a, cfg.annotations()) ||
        annotationMatchesAny(a, cfg.fieldAnnotations()) ||
        annotationMatchesAny(a, cfg.namedComponentAnnotations()) ||
        annotationMatchesAny(a, cfg.propertyRefAnnotations()) ||
        annotationMatchesAny(a, bp.entityAnnotations()) ||
        annotationMatchesAny(a, bp.beanAnnotations()) ||
        annotationMatchesAny(a, bp.fieldDiAnnotations()) ||
        annotationMatchesAny(a, models.test().mockAnnotations()) ||
        annotationMatchesAny(a, annos.lifecycleAnnotations())
}
