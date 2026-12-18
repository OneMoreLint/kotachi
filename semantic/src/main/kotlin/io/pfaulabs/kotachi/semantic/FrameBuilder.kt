package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import java.util.IdentityHashMap

/** Array classes whose constructor runs its initializer lambda in place. */
private val ARRAY_CLASSES = setOf(
    "kotlin.Array", "kotlin.BooleanArray", "kotlin.ByteArray", "kotlin.CharArray", "kotlin.ShortArray",
    "kotlin.IntArray", "kotlin.LongArray", "kotlin.FloatArray", "kotlin.DoubleArray",
)

/** Builds enclosing lambda/local/object [Frame] chains for call references. */
internal class FrameBuilder(
    private val sourceIndex: SourceIndex,
    private val symbolResolver: SymbolResolver,
    private val keyByPsi: Map<PsiElement, String>,
) {
    private val dispatchers = DispatcherResolver(symbolResolver)
    private val frameCache = IdentityHashMap<PsiElement, Frame>() // determinism: lookup only

    fun frames(session: KaSession, element: PsiElement): List<Frame> = with(session) {
        val frames = ArrayList<Frame>()
        var p = element.parent
        while (p != null && p !is KtFile) {
            if (p is KtDeclaration && keyByPsi.containsKey(p)) {
                break
            }

            when (p) {
                is KtLambdaExpression -> frames += frameCache.getOrPut(p) { lambdaFrame(p) }

                is KtNamedFunction ->
                    if (p.name == null) {
                        frames += frameCache.getOrPut(p) { lambdaFrame(p) }
                    } else {
                        val suspend = p.hasModifier(KtTokens.SUSPEND_KEYWORD)
                        frames += Frame("local-fun", suspend = suspend, pos = sourceIndex.pos(p))
                    }

                is KtClassOrObject -> frames += Frame("object", pos = sourceIndex.pos(p))
            }

            p = p.parent
        }

        frames
    }

    private fun KaSession.lambdaFrame(function: KtExpression): Frame {
        val framePos = sourceIndex.pos(function)
        val suspend = (function.expressionType as? KaFunctionType)?.isSuspend == true
        val call = enclosingLambdaCall(function) ?: return Frame("lambda", suspend = suspend, pos = framePos)
        val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
        val callee = resolved?.symbol
        val calleeId = callee?.let { symbolResolver.targetOf(this, it)?.key }
        // An inline function runs the lambda in place, unless the parameter opts out; so do the array
        // constructors that take an initializer (`LongArray(n) { … }`).
        val parameter = resolved?.valueArgumentMapping?.get(function)?.symbol
        val inlineCallee = (callee as? KaNamedFunctionSymbol)?.isInline == true ||
            (callee as? KaConstructorSymbol)?.containingClassId?.asFqNameString() in ARRAY_CLASSES
        val inline = inlineCallee && parameter != null && !parameter.isNoinline
        if (inline) {
            return Frame(kind = "lambda", callee = calleeId, suspend = suspend, inline = true, pos = framePos)
        }

        return Frame(
            kind = "lambda",
            callee = calleeId,
            calleeArgs = calleeArguments(call),
            dispatcher = callDispatcher(call),
            suspend = suspend,
            inline = false,
            chained = chainedCalls(call),
            pos = framePos,
        )
    }

    /**
     * Every name in the call's non-lambda arguments (`launch(dispatcher)`,
     * `withContext(NonCancellable + Dispatchers.IO)`); a parameter or local has no id, so it is given by name.
     */
    private fun KaSession.calleeArguments(call: KtCallExpression): List<String> = call.valueArguments.flatMap { arg ->
        val expression = arg.getArgumentExpression()
        if (expression == null || expression is KtLambdaExpression) {
            return@flatMap emptyList()
        }

        val names = PsiTreeUtil.collectElementsOfType(expression, KtNameReferenceExpression::class.java)
        names.mapNotNull { name ->
            val symbol = name.mainReference.resolveToSymbol()
            symbol?.let { symbolResolver.targetOf(this, it)?.key }
                ?: (symbol as? KaVariableSymbol)?.let { "local|${name.getReferencedName()}" }
        }
    }.distinct().sorted()

    /** The dispatcher [call]'s callee or arguments select; the last one wins, as in a context sum. */
    private fun KaSession.callDispatcher(call: KtCallExpression): String? {
        val arguments =
            call.valueArguments.mapNotNull { it.getArgumentExpression() }.filter { it !is KtLambdaExpression }
        return (listOfNotNull(call.calleeExpression) + arguments)
            .mapNotNull { dispatchers.dispatcherOf(this, it) }
            .lastOrNull()
    }

    /** Calls applied to [call]'s result, as in `flow { ... }.flowOn(Dispatchers.IO)`. */
    private fun KaSession.chainedCalls(call: KtCallExpression): List<String> {
        val chained = ArrayList<String>()
        var current: KtExpression = call
        (current.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == current }?.let {
            current = it
        }
        while (true) {
            val outer = current.parent as? KtDotQualifiedExpression ?: break
            if (outer.receiverExpression != current) {
                break
            }

            val selector = outer.selectorExpression as? KtCallExpression ?: break
            recordChainedSelector(selector, chained)
            current = outer
        }

        return chained
    }

    private fun KaSession.recordChainedSelector(selector: KtCallExpression, chained: MutableList<String>) {
        val callee = selector.resolveToCall()?.successfulFunctionCallOrNull()?.symbol
        callee?.let { symbolResolver.targetOf(this, it)?.key }?.let { chained += it }
        for (valueArg in selector.valueArguments) {
            val arg = valueArg.getArgumentExpression() ?: continue
            val dispatcher = dispatchers.dispatcherOf(this, arg)
            if (dispatcher != null) {
                chained += "arg:$dispatcher"
                continue
            }

            val name = (arg as? KtDotQualifiedExpression)?.selectorExpression as? KtNameReferenceExpression
                ?: arg as? KtNameReferenceExpression
            val symbol = name?.mainReference?.resolveToSymbol() ?: continue
            symbolResolver.targetOf(this, symbol)?.key?.let { chained += "arg:$it" }
        }
    }
}

private fun enclosingLambdaCall(function: KtExpression): KtCallExpression? {
    var argument: PsiElement? = outermostParenthesized(function).parent
    if (argument is KtLabeledExpression) {
        argument = argument.parent
    }

    return when (argument) {
        is KtLambdaArgument -> argument.parent as? KtCallExpression
        is KtValueArgument -> (argument.parent as? KtValueArgumentList)?.parent as? KtCallExpression
        else -> null
    }
}
