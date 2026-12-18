package io.pfaulabs.kotachi.semantic

import io.pfaulabs.deslop.jvm.model.SemanticModels
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.name.ClassId
import java.util.HashMap
import java.util.HashSet
import java.util.TreeSet

private data class MethodTarget(val ownerFq: String, val methodName: String, val ownerClassId: ClassId?)

/**
 * Classifies external calls against declarative [SemanticModels] (blocking calls with subtype
 * matching and non-blocking overrides, sleep calls, and wall-clock calls) so rules never hardcode
 * library call lists.
 */
internal class SemanticCallClassifier(models: SemanticModels) {
    private val blocking = CallSpecMatcher.compile(models.blockingCalls())
    private val nonBlocking = CallSpecMatcher.compile(models.nonBlockingCalls())
    private val sleep = CallSpecMatcher.compile(models.sleepCalls())
    private val wallClockZeroArgTypes: Set<String>
    private val wallClockCalls: CallSpecMatcher
    private val supertypeCache = HashMap<ClassId, Set<String>>() // determinism: lookup only

    init {
        val zeroArg = TreeSet<String>()
        val callSpecs = ArrayList<String>()
        for (entry in models.wallClocks()) {
            if ('#' in entry) {
                callSpecs += entry
            } else {
                zeroArg += entry
            }
        }

        wallClockZeroArgTypes = zeroArg
        wallClockCalls = CallSpecMatcher.compile(callSpecs)
    }

    /** Clears per-unit supertype cache while keeping precompiled [CallSpecMatcher]s reused across units. */
    fun clearUnitCache() {
        supertypeCache.clear()
    }

    fun classifyExternalCall(session: KaSession, symbol: KaSymbol, hasArgs: Boolean, flags: MutableSet<String>) {
        with(session) {
            val (ownerFq, methodName, ownerClassId) = resolveOwnerAndMethod(symbol) ?: return
            var resolvedSupertypes: Set<String>? = null
            val supertypes: () -> Set<String> = {
                resolvedSupertypes ?: ownerClassId?.let { supertypeFqNames(it) }.orEmpty().also {
                    resolvedSupertypes = it
                }
            }

            if (!nonBlocking.matches(ownerFq, methodName, supertypes) &&
                blocking.matches(ownerFq, methodName, supertypes)
            ) {
                flags += "blocking"
            }

            if (sleep.matchesDirect(ownerFq, methodName)) {
                flags += "sleep"
            }

            if (isWallClock(ownerFq, methodName, hasArgs)) {
                flags += "wall-clock"
            }
        }
    }

    private fun isWallClock(ownerFq: String, methodName: String, hasArgs: Boolean): Boolean {
        if (ownerFq in wallClockZeroArgTypes && methodName == "now" && !hasArgs) {
            return true
        }

        if (methodName == "<init>") {
            return !hasArgs && wallClockCalls.matchesDirect(ownerFq, methodName)
        }

        return !(methodName == "now" && hasArgs) && wallClockCalls.matchesDirect(ownerFq, methodName)
    }

    private fun resolveOwnerAndMethod(symbol: KaSymbol): MethodTarget? = when (symbol) {
        is KaConstructorSymbol -> {
            val classId = symbol.containingClassId ?: return null
            MethodTarget(classId.asFqNameString(), "<init>", classId)
        }

        is KaCallableSymbol -> {
            val callableId = symbol.callableId ?: return null
            val classId = callableId.classId
            val owner = classId?.asFqNameString() ?: callableId.packageName.asString()
            MethodTarget(owner, callableId.callableName.asString(), classId)
        }

        else -> null
    }

    private fun KaSession.supertypeFqNames(start: ClassId): Set<String> = supertypeCache.getOrPut(start) {
        val visited = TreeSet<String>()
        val seenIds = HashSet<ClassId>() // determinism: lookup only
        val queue = ArrayDeque<ClassId>()
        seenIds += start
        queue.addLast(start)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val cls = findClass(current) ?: continue
            for (superType in cls.superTypes) {
                val classType = superType as? KaClassType ?: continue
                val superId = classType.classId
                val fq = superId.asFqNameString()
                if (fq == "kotlin.Any" || fq == "java.lang.Object") {
                    continue
                }

                visited += fq
                if (seenIds.add(superId)) {
                    queue.addLast(superId)
                }
            }
        }

        visited
    }
}

private class MethodPattern(
    private val exact: Set<String>,
    private val prefixes: List<String>,
    private val all: Boolean,
) {
    fun matches(methodName: String): Boolean = all || methodName in exact || prefixes.any { methodName.startsWith(it) }
}

private class CallSpecMatcher(private val byOwner: Map<String, MethodPattern>) {
    fun matchesDirect(ownerFq: String, methodName: String): Boolean = byOwner[ownerFq]?.matches(methodName) == true

    fun matches(ownerFq: String, methodName: String, supertypes: () -> Set<String>): Boolean {
        if (matchesDirect(ownerFq, methodName)) {
            return true
        }

        return supertypes().any { matchesDirect(it, methodName) }
    }

    companion object {
        fun compile(specs: Collection<String>): CallSpecMatcher {
            val exactByOwner = HashMap<String, MutableSet<String>>() // determinism: lookup only
            val prefixByOwner = HashMap<String, MutableSet<String>>() // determinism: lookup only
            val allByOwner = HashSet<String>() // determinism: lookup only
            val owners = TreeSet<String>()

            for (raw in specs) {
                val hash = raw.indexOf('#')
                if (hash <= 0 || hash >= raw.length - 1) {
                    continue
                }

                val owner = raw.substring(0, hash)
                val method = raw.substring(hash + 1)
                owners += owner
                when {
                    method == "*" -> allByOwner += owner
                    method.endsWith("*") -> prefixByOwner.getOrPut(owner) { TreeSet() } += method.dropLast(1)
                    else -> exactByOwner.getOrPut(owner) { TreeSet() } += method
                }
            }

            val compiled = HashMap<String, MethodPattern>() // determinism: lookup only
            for (owner in owners) {
                compiled[owner] = MethodPattern(
                    exact = exactByOwner[owner].orEmpty(),
                    prefixes = prefixByOwner[owner]?.toList().orEmpty(),
                    all = owner in allByOwner,
                )
            }

            return CallSpecMatcher(compiled)
        }
    }
}
