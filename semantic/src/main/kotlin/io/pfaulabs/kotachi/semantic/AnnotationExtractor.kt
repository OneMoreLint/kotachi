package io.pfaulabs.kotachi.semantic

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.annotations.KaAnnotation
import org.jetbrains.kotlin.analysis.api.annotations.KaAnnotationValue
import org.jetbrains.kotlin.analysis.api.base.KaConstantValue
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import java.util.HashMap
import java.util.HashSet
import java.util.TreeMap
import java.util.TreeSet

/** Meta-annotations of annotations that only say who may use a declaration. */
private val USE_MARKERS = setOf("kotlin.RequiresOptIn", "kotlin.DslMarker")

private val SKIPPED_META_PREFIXES = listOf("kotlin.annotation.", "java.lang.annotation.")
private const val KOTLIN_METADATA = "kotlin.Metadata"

/**
 * Extracts [AnnotationFact] entries (including transitive meta-annotations and named string
 * arguments) for declarations and parameters within a [KaSession].
 */
internal class AnnotationExtractor {
    private val metaCache = HashMap<ClassId, List<String>>() // determinism: lookup only
    private val useMarkerCache = HashMap<ClassId, Boolean>() // determinism: lookup only

    /** Clears per-unit resolution caches so symbols from one unit's classpath cannot leak into another. */
    fun clearCache() {
        metaCache.clear()
        useMarkerCache.clear()
    }

    /**
     * Annotations of the declaration, of a property's backing field (`@Transient`, `@field:Inject`)
     * and of a constructor property's parameter (`@param:Json`). Opt-in and DSL markers are left out.
     */
    fun extractDeclAnnotations(
        session: KaSession,
        element: KtDeclaration,
        symbol: KaDeclarationSymbol,
    ): List<AnnotationFact> = with(session) {
        val owners = listOfNotNull(
            symbol,
            (symbol as? KaPropertySymbol)?.backingFieldSymbol,
            (element as? KtParameter)?.symbol,
        )
        collectAnnotations(owners.flatMap { it.annotations })
    }

    fun extractParamAnnotations(session: KaSession, parameter: KaValueParameterSymbol): List<AnnotationFact> =
        with(session) { collectAnnotations(parameter.annotations) }

    private fun KaSession.collectAnnotations(annotations: List<KaAnnotation>): List<AnnotationFact> {
        if (annotations.isEmpty()) {
            return emptyList()
        }

        val attrsByFq = TreeMap<String, TreeMap<String, MutableList<String>>>()
        val metasByFq = TreeMap<String, List<String>>()
        for (annotation in annotations) {
            val classId = annotation.classId ?: continue
            if (isUseMarker(classId)) {
                continue
            }

            val fqName = classId.asFqNameString()
            metasByFq.putIfAbsent(fqName, metaAnnotationsOf(classId))
            val attrMap = attrsByFq.getOrPut(fqName) { TreeMap() }
            for (arg in annotation.arguments) {
                val values = ArrayList<String>()
                extractStringValues(arg.expression, values)
                if (values.isNotEmpty()) {
                    attrMap.getOrPut(arg.name.asString()) { ArrayList() }.addAll(values)
                }
            }
        }

        return metasByFq.map { (fqName, metas) ->
            val attrs = attrsByFq[fqName].orEmpty().mapValuesTo(TreeMap()) { (_, values) -> values.distinct() }
            AnnotationFact(fqName = fqName, metaAnnotations = metas, attrStrings = attrs)
        }
    }

    private fun KaSession.isUseMarker(classId: ClassId): Boolean = useMarkerCache.getOrPut(classId) {
        val marks = findClass(classId)?.annotations ?: return@getOrPut false
        marks.any { it.classId?.asFqNameString() in USE_MARKERS }
    }

    private fun KaSession.metaAnnotationsOf(start: ClassId): List<String> = metaCache.getOrPut(start) {
        val visited = TreeSet<String>()
        val seenIds = HashSet<ClassId>() // determinism: lookup only
        val queue = ArrayDeque<ClassId>()
        seenIds += start
        queue.addLast(start)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val cls = findClass(current) ?: continue
            for (meta in cls.annotations) {
                val metaId = meta.classId ?: continue
                val fq = metaId.asFqNameString()
                if (fq == KOTLIN_METADATA || SKIPPED_META_PREFIXES.any { fq.startsWith(it) }) {
                    continue
                }

                if (visited.add(fq) && seenIds.add(metaId)) {
                    queue.addLast(metaId)
                }
            }
        }

        visited.toList()
    }

    private fun extractStringValues(value: KaAnnotationValue, out: MutableList<String>) {
        when (value) {
            is KaAnnotationValue.ConstantValue -> {
                val str = (value.value as? KaConstantValue.StringValue)?.value
                if (str != null) {
                    out += str
                }
            }

            is KaAnnotationValue.ArrayValue -> {
                for (item in value.values) {
                    extractStringValues(item, out)
                }
            }

            else -> {}
        }
    }
}
