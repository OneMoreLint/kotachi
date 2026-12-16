package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertyAccessorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList

/** Array classes whose constructor runs its initializer lambda in place. */
private val ARRAY_CLASSES = setOf(
    "kotlin.Array", "kotlin.BooleanArray", "kotlin.ByteArray", "kotlin.CharArray", "kotlin.ShortArray",
    "kotlin.IntArray", "kotlin.LongArray", "kotlin.FloatArray", "kotlin.DoubleArray",
)

/** Resolves symbol keys and builds enclosing lambda/local/object [Frame] chains. */
internal class FrameBuilder(private val walker: FileWalker) {
    private val dispatchers = DispatcherResolver(this)

    fun KaSession.calleeKey(call: KtElement): String? {
        val symbol = when (call) {
            is KtCallElement -> call.resolveToCall()?.successfulFunctionCallOrNull()?.symbol
            is KtSimpleNameExpression -> call.mainReference.resolveToSymbol()
            else -> null
        } ?: return null

        return targetOf(symbol)?.first
    }

    fun KaSession.frames(element: PsiElement): List<Frame> {
        val frames = ArrayList<Frame>()
        var p = element.parent
        while (p != null && p !is KtFile) {
            if (p is KtDeclaration && walker.keyByPsi.containsKey(p)) {
                break
            }

            when (p) {
                is KtLambdaExpression -> frames += walker.frameCache.getOrPut(p) { lambdaFrame(p) }

                is KtNamedFunction ->
                    if (p.name == null) {
                        frames += walker.frameCache.getOrPut(p) { lambdaFrame(p) }
                    } else {
                        val suspend = p.hasModifier(KtTokens.SUSPEND_KEYWORD)
                        frames += Frame("local-fun", suspend = suspend, pos = walker.pos(p))
                    }

                is KtClassOrObject -> frames += Frame("object", pos = walker.pos(p))
            }

            p = p.parent
        }

        return frames
    }

    private fun KaSession.lambdaFrame(function: KtExpression): Frame {
        val framePos = walker.pos(function)
        val suspend = (function.expressionType as? KaFunctionType)?.isSuspend == true
        val call = enclosingLambdaCall(function) ?: return Frame("lambda", suspend = suspend, pos = framePos)
        val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
        val callee = resolved?.symbol
        val calleeId = callee?.let { targetOf(it)?.first }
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
            symbol?.let { targetOf(it)?.first }
                ?: (symbol as? KaVariableSymbol)?.let { "local|${name.getReferencedName()}" }
        }
    }.distinct().sorted()

    /** The dispatcher [call]'s callee or arguments select; the last one wins, as in a context sum. */
    private fun KaSession.callDispatcher(call: KtCallExpression): String? {
        val arguments =
            call.valueArguments.mapNotNull { it.getArgumentExpression() }.filter { it !is KtLambdaExpression }
        return (listOfNotNull(call.calleeExpression) + arguments).mapNotNull {
            with(dispatchers) { dispatcherOf(it) }
        }.lastOrNull()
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
        callee?.let { targetOf(it)?.first }?.let { chained += it }
        for (valueArg in selector.valueArguments) {
            val arg = valueArg.getArgumentExpression() ?: continue
            val dispatcher = with(dispatchers) { dispatcherOf(arg) }
            if (dispatcher != null) {
                chained += "arg:$dispatcher"
                continue
            }

            val name = (arg as? KtDotQualifiedExpression)?.selectorExpression as? KtNameReferenceExpression
                ?: arg as? KtNameReferenceExpression
            val symbol = name?.mainReference?.resolveToSymbol() ?: continue
            targetOf(symbol)?.first?.let { chained += "arg:$it" }
        }
    }

    /**
     * The fact id a resolved symbol stands for, and whether it was reached through a
     * plugin-generated member. Constructors stand for their class, accessors for their
     * property. Local declarations have no id.
     */
    fun KaSession.targetOf(raw: KaSymbol): Pair<String, Boolean>? {
        val original = if (raw is KaCallableSymbol) raw.fakeOverrideOriginal else raw
        if (original is KaValueParameterSymbol) {
            val psi = original.psi as? KtParameter ?: return null
            return walker.keyOfPsi(this, psi)?.let { it to false }
        }

        val symbol = unwrapMemberOwner(original) ?: return null
        val (projectKey, generated) = projectKeyOf(symbol)
        if (projectKey != null) {
            return projectKey to generated
        }

        val external = when (symbol) {
            is KaClassLikeSymbol -> symbol.classId?.asFqNameString()
            is KaCallableSymbol -> symbol.callableId?.asSingleFqName()?.asString()
            else -> null
        } ?: return null

        return "ext|$external" to generated
    }

    private fun KaSession.projectKeyOf(symbol: KaSymbol): Pair<String?, Boolean> {
        var generated = false
        var current: KaSymbol? = symbol
        while (current != null) {
            val psi = current.psi
            if (psi != null) {
                val file = psi.containingFile
                val inProject = file is KtFile && walker.unitOfFile.containsKey(file)
                val key = if (inProject) walker.keyOfPsi(this, psi) else null
                return key to generated
            }

            val pluginOrigin =
                current.origin == KaSymbolOrigin.PLUGIN || current.origin == KaSymbolOrigin.SOURCE_MEMBER_GENERATED
            if (!pluginOrigin) {
                break
            }

            generated = true
            current = current.containingDeclaration
        }

        return null to generated
    }

    private fun KaSession.unwrapMemberOwner(symbol: KaSymbol): KaSymbol? = when (symbol) {
        is KaConstructorSymbol -> symbol.containingDeclaration
        is KaPropertyAccessorSymbol -> symbol.containingDeclaration
        is KaBackingFieldSymbol -> symbol.owningProperty
        else -> symbol
    }
}

private fun enclosingLambdaCall(function: KtExpression): KtCallExpression? {
    var argument: PsiElement? = function.parent
    while (argument is KtParenthesizedExpression) {
        argument = argument.parent
    }

    if (argument is KtLabeledExpression) {
        argument = argument.parent
    }

    return when (argument) {
        is KtLambdaArgument -> argument.parent as? KtCallExpression
        is KtValueArgument -> (argument.parent as? KtValueArgumentList)?.parent as? KtCallExpression
        else -> null
    }
}
