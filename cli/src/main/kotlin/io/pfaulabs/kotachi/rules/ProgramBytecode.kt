package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import java.util.TreeSet

fun Program.hasReflectiveSerializer(unitId: String): Boolean = reflectiveUnitCache.getOrPut(unitId) {
    val unit = units[unitId] ?: return@getOrPut false
    models.hasReflectiveSerializer(unit.externalArtifacts, unit.libraries)
}

fun Program.hasDiContainer(unitId: String): Boolean = diUnitCache.getOrPut(unitId) {
    val unit = units[unitId] ?: return@getOrPut false
    models.hasDiContainer(unit.externalArtifacts, unit.libraries)
}

fun Program.hasRuntimeProjectAnnotation(decl: Decl): Boolean =
    runtimeProjectAnnotations.isNotEmpty() && decl.annotationUses.any { it.fqName in runtimeProjectAnnotations }

/** True when [decl] carries a framework annotation from [LibraryModels] or a runtime-inspected project one. */
fun Program.hasFrameworkAnnotation(decl: Decl): Boolean =
    hasKnownModelAnnotation(decl) || hasRuntimeProjectAnnotation(decl)

/**
 * True when [decl], its enclosing type, or any supertype in its hierarchy carries an annotation
 * listed in `[reflection] proxy_type_annotations` (including meta-annotations).
 */
fun Program.hasProxyTypeAnnotation(decl: Decl): Boolean {
    val proxyAnnos = models.reflection().proxyTypeAnnotations()
    if (proxyAnnos.isEmpty()) {
        return false
    }

    if (hasMatchingAnnotation(decl, proxyAnnos)) {
        return true
    }

    val owners = if (decl.kind in TYPE_KINDS) listOf(decl) else ancestors(decl).filter { it.kind in TYPE_KINDS }
    return owners.any { owner ->
        hasMatchingAnnotation(owner, proxyAnnos) ||
            supertypeFqNames(owner).any { supFq ->
                declsByFqName[supFq].orEmpty().any { hasMatchingAnnotation(it, proxyAnnos) }
            }
    }
}

/** Transitive supertype FQCNs of [decl], covering both project and external (`ext|`) supertypes. */
fun Program.supertypeFqNames(decl: Decl): Set<String> = supertypeFqCache.getOrPut(decl.key) {
    val visited = TreeSet<String>()
    val seenKeys = TreeSet<String>()
    val queue = ArrayDeque<Decl>()
    seenKeys += decl.key
    queue.addLast(decl)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        for (raw in current.supertypes) {
            val stripped = raw.substringBefore('<')
            if (stripped.startsWith("ext|")) {
                visited += stripped.removePrefix("ext|")
            } else {
                val target = decls[stripped]
                if (target != null) {
                    visited += target.fqName
                    if (seenKeys.add(target.key)) {
                        queue.addLast(target)
                    }
                }
            }
        }
    }

    visited
}

/** True when compiled sibling JVM bytecode references [decl] (type, method, or property). */
fun Program.isBytecodeReferenced(decl: Decl): Boolean {
    if (!scannedOtherBytecode) {
        return false
    }

    if (decl.kind in TYPE_KINDS) {
        return decl.fqName in bytecodeTypes
    }

    val owners = jvmOwnerFqNames(decl)
    return when (decl.kind) {
        DeclKind.FUN -> owners.any { owner ->
            val methods = bytecodeMethodsByOwner[owner] ?: return@any false
            decl.name in methods || "${decl.name}\$default" in methods
        }

        DeclKind.PROPERTY -> owners.any { owner ->
            val fields = bytecodeFieldsByOwner[owner]
            val methods = bytecodeMethodsByOwner[owner]
            (fields != null && decl.name in fields) ||
                (methods != null && jvmPropertyNames(decl.name, includeSetter = true).any { it in methods })
        }

        else -> false
    }
}

/** True when compiled sibling JVM bytecode reads [decl] (field access or getter, excluding setter-only calls). */
fun Program.isBytecodePropertyRead(decl: Decl): Boolean {
    if (!scannedOtherBytecode || decl.kind != DeclKind.PROPERTY) {
        return false
    }

    return jvmOwnerFqNames(decl).any { owner ->
        val fields = bytecodeFieldsByOwner[owner]
        val methods = bytecodeMethodsByOwner[owner]
        (fields != null && decl.name in fields) ||
            (methods != null && jvmPropertyNames(decl.name, includeSetter = false).any { it in methods })
    }
}

/** Java/sibling bytecode or inactive-variant sources read [decl] or its JVM getter (`getFoo`, `isFoo`). */
internal fun Program.isJavaPropertyReferenced(decl: Decl): Boolean = isBytecodePropertyRead(decl) ||
    jvmPropertyNames(decl.name, includeSetter = false).any { it in javaIdentifiers } ||
    decl.name in javaIdentifiers

private fun Program.jvmOwnerFqNames(decl: Decl): List<String> {
    val parent = decl.parent?.let { decls[it] } ?: return listOf(fileFacadeName(decl))
    if (parent.kind == DeclKind.COMPANION) {
        return listOfNotNull(parent.fqName, parent.parent?.let { decls[it]?.fqName })
    }

    return listOf(parent.fqName)
}

private fun jvmPropertyNames(name: String, includeSetter: Boolean): List<String> {
    if (name.startsWith("is") && name.length > 2 && name[2].isUpperCase()) {
        return if (includeSetter) listOf(name, "set${name.substring(2)}") else listOf(name)
    }

    val capitalized = name.replaceFirstChar { it.uppercase() }
    return if (includeSetter) {
        listOf("get$capitalized", "is$capitalized", "set$capitalized")
    } else {
        listOf("get$capitalized", "is$capitalized")
    }
}
