package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind

/** True when compiled sibling JVM bytecode references [decl] (type, method, or property). */
internal fun Program.isBytecodeReferenced(decl: Decl): Boolean {
    if (!scannedOtherBytecode) {
        return false
    }

    if (decl.isType) {
        return decl.fqName in bytecodeTypes
    }

    return when (decl.kind) {
        DeclKind.FUN -> jvmOwnerFqNames(decl).any { owner ->
            val methods = bytecodeMethodsByOwner[owner] ?: return@any false
            decl.name in methods || "${decl.name}\$default" in methods
        }

        DeclKind.PROPERTY -> isBytecodePropertyAccessed(decl, includeSetter = true)

        else -> false
    }
}

/** Java/sibling bytecode or inactive-variant sources read [decl] or its JVM getter (`getFoo`, `isFoo`). */
internal fun Program.isJavaPropertyReferenced(decl: Decl): Boolean {
    val bytecodeRead = scannedOtherBytecode && decl.kind == DeclKind.PROPERTY &&
        isBytecodePropertyAccessed(decl, includeSetter = false)
    return bytecodeRead ||
        jvmPropertyNames(decl.name, includeSetter = false).any { it in javaIdentifiers } ||
        decl.name in javaIdentifiers
}

private fun Program.isBytecodePropertyAccessed(decl: Decl, includeSetter: Boolean): Boolean =
    jvmOwnerFqNames(decl).any { owner ->
        val fields = bytecodeFieldsByOwner[owner]
        val methods = bytecodeMethodsByOwner[owner]
        (fields != null && decl.name in fields) ||
            (methods != null && jvmPropertyNames(decl.name, includeSetter).any { it in methods })
    }

private fun Program.jvmOwnerFqNames(decl: Decl): List<String> {
    val parent = parentOf(decl) ?: return listOf(fileFacadeName(decl))
    if (parent.kind == DeclKind.COMPANION) {
        return listOfNotNull(parent.fqName, parentOf(parent)?.fqName)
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
