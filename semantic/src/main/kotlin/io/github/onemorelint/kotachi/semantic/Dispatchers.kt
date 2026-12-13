package io.github.onemorelint.kotachi.semantic

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression

/** [Frame.dispatcher] of a dispatcher kotachi cannot follow: a parameter, a `var`, a project function's result. */
const val INJECTED_DISPATCHER = "injected"

private val DISPATCHER = ClassId.topLevel(FqName("kotlinx.coroutines.CoroutineDispatcher"))
private val CONTEXT = ClassId.topLevel(FqName("kotlin.coroutines.CoroutineContext"))
private const val LIMITED_PARALLELISM = "ext|kotlinx.coroutines.CoroutineDispatcher.limitedParallelism"
private const val MAX_HOPS = 4

/**
 * Where the dispatcher a coroutine-context expression selects comes from, followed through `val`
 * initializers, `+` (the right side wins) and `limitedParallelism`: an external property
 * (`ext|kotlinx.coroutines.Dispatchers.IO`), the external call that made it
 * (`ext|kotlinx.coroutines.asCoroutineDispatcher`), or [INJECTED_DISPATCHER].
 */
internal class DispatcherResolver(private val frames: FrameBuilder) {
    /** Null when [expression] selects no dispatcher (`NonCancellable`, a lambda, a string). */
    fun KaSession.dispatcherOf(expression: KtExpression?, hops: Int = 0): String? {
        val bare = KtPsiUtil.safeDeparenthesize(expression ?: return null)
        if (bare is KtBinaryExpression && bare.operationToken == KtTokens.PLUS) {
            return dispatcherOf(bare.right, hops) ?: dispatcherOf(bare.left, hops)
        }

        val type = bare.expressionType ?: return null
        // A plain `CoroutineContext` may hold a dispatcher; `Job`, `CoroutineName` and the like never do.
        if (!type.isSubtypeOf(DISPATCHER) && (type as? KaClassType)?.classId != CONTEXT) {
            return null
        }

        return when (val selector = (bare as? KtQualifiedExpression)?.selectorExpression ?: bare) {
            is KtCallExpression -> callOrigin(selector, (bare as? KtQualifiedExpression)?.receiverExpression, hops)
            is KtNameReferenceExpression -> nameOrigin(selector, hops)
            else -> INJECTED_DISPATCHER
        }
    }

    private fun KaSession.callOrigin(call: KtCallExpression, receiver: KtExpression?, hops: Int): String {
        val symbol = call.resolveToCall()?.successfulFunctionCallOrNull()?.symbol ?: return INJECTED_DISPATCHER
        val key = with(frames) { targetOf(symbol) }?.first
        return when {
            key == LIMITED_PARALLELISM -> dispatcherOf(receiver, hops) ?: INJECTED_DISPATCHER
            key == null || !key.startsWith("ext|") -> INJECTED_DISPATCHER
            else -> key
        }
    }

    private fun KaSession.nameOrigin(name: KtNameReferenceExpression, hops: Int): String? {
        // `Dispatchers.IO { ... }` resolves the name to both the property and `invoke`.
        val symbol = name.mainReference.resolveToSymbols().filterIsInstance<KaVariableSymbol>().firstOrNull()
            ?: return INJECTED_DISPATCHER
        val key = with(frames) { targetOf(symbol) }?.first
        if (key != null && key.startsWith("ext|")) {
            return key
        }

        val property = (symbol.psi as? KtProperty)?.takeIf { !it.isVar && it.getter == null && !it.hasDelegate() }
        val initializer = property?.initializer
        return if (initializer == null || hops >= MAX_HOPS) {
            INJECTED_DISPATCHER
        } else {
            dispatcherOf(initializer, hops + 1)
        }
    }
}
