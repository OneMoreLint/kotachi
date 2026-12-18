package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType

/**
 * Reads [Stub]s: functions whose body is a constant, with the comments around them. Which
 * comments call the constant a placeholder is the rule's business; this only records them.
 */
internal class StubReader(private val pos: (PsiElement) -> Pos) {
    fun read(session: KaSession, function: KtNamedFunction, key: String): Stub? {
        val body = function.bodyExpression ?: return null
        val returns = with(session) {
            if (body is KtBlockExpression) blockResult(function, body) else body.takeIf { isConstant(it) }?.text
        } ?: return null
        val comments = comments(function)
        val owner = function.getStrictParentOfType<KtClassOrObject>()
        val classComments = owner?.let { leadingComments(it) + listOfNotNull(it.docComment) }.orEmpty()
            .mapNotNull { cleanComment(it.text) }
        if (comments.isEmpty() && classComments.isEmpty()) {
            return null
        }

        return Stub(key, returns, comments, pos(body), classComments)
    }

    /** The constant a block returns after side calls only, or null when it does anything else. */
    private fun KaSession.blockResult(function: KtNamedFunction, block: KtBlockExpression): String? {
        val statements = block.statements
        val last = statements.lastOrNull()
        val returnsUnit = function.symbol.returnType.isUnitType
        if (statements.dropLast(1).any { !isSideCall(it) }) {
            return null
        }

        return when {
            last == null -> if (returnsUnit) "" else null

            last is KtReturnExpression -> {
                val value = last.returnedExpression
                when {
                    value == null -> if (returnsUnit) "" else null
                    isConstant(value) -> value.text
                    else -> null
                }
            }

            returnsUnit && isSideCall(last) -> ""

            else -> null
        }
    }

    /** Logging, printing and waiting: what a simulated operation does before it returns its constant. */
    private fun isSideCall(expression: KtExpression): Boolean {
        val qualified = expression as? KtDotQualifiedExpression
        val call = (qualified?.selectorExpression ?: expression) as? KtCallExpression ?: return false
        val name = call.calleeExpression?.text ?: return false
        val receiver = qualified?.receiverExpression?.text

        return when {
            receiver == null -> name in UNQUALIFIED_SIDE_CALLS
            name == "sleep" -> true
            else -> name in LOG_LEVELS && (receiver.contains("log", ignoreCase = true) || receiver == "Timber")
        }
    }

    private fun KaSession.isConstant(expression: KtExpression?): Boolean = when (expression) {
        null -> false
        is KtNameReferenceExpression -> isConstantName(expression)
        is KtCallExpression -> isConstantCall(expression)
        is KtDotQualifiedExpression -> isConstantQualified(expression)
        else -> isLiteral(expression)
    }

    /** `1`, `-1`, `"text"`, `null`, `(true)`, `"a" to 1`. */
    private fun KaSession.isLiteral(expression: KtExpression): Boolean = when (expression) {
        is KtConstantExpression -> true

        is KtStringTemplateExpression -> !expression.hasInterpolation()

        is KtParenthesizedExpression -> isConstant(expression.expression)

        is KtPrefixExpression -> expression.operationToken == KtTokens.MINUS && isConstant(expression.baseExpression)

        is KtBinaryExpression ->
            expression.operationReference.getReferencedName() == "to" &&
                isConstant(expression.left) &&
                isConstant(expression.right)

        else -> false
    }

    /** `Result.success(Unit)`, `Status.OK`: a call or a name on a type. */
    private fun KaSession.isConstantQualified(expression: KtDotQualifiedExpression): Boolean {
        val receiver = expression.receiverExpression
        val typeReceiver = receiver is KtNameReferenceExpression &&
            receiver.mainReference.resolveToSymbol() is KaClassLikeSymbol

        return when (val selector = expression.selectorExpression) {
            is KtCallExpression -> typeReceiver && isConstantCall(selector)
            is KtNameReferenceExpression -> typeReceiver && isConstantName(selector)
            else -> false
        }
    }

    /** `Unit` and enum entries. */
    private fun KaSession.isConstantName(name: KtNameReferenceExpression): Boolean =
        when (val symbol = name.mainReference.resolveToSymbol()) {
            is KaEnumEntrySymbol -> true

            is KaClassSymbol ->
                symbol.classKind == KaClassKind.OBJECT &&
                    symbol.classId?.asFqNameString() == "kotlin.Unit"

            else -> false
        }

    /** A constructor or an empty-or-literal collection factory, with constant arguments and no lambda. */
    private fun KaSession.isConstantCall(call: KtCallExpression): Boolean {
        if (call.lambdaArguments.isNotEmpty() || call.valueArguments.any { !isConstant(it.getArgumentExpression()) }) {
            return false
        }

        val symbol = call.resolveToCall()?.successfulFunctionCallOrNull()?.symbol ?: return false

        return symbol is KaConstructorSymbol || symbol.callableId?.asSingleFqName()?.asString() in CONSTANT_FACTORIES
    }

    /** Comments inside the function and its KDoc, and those right above it and after it on its last line. */
    private fun comments(function: KtNamedFunction): List<String> {
        val found = ArrayList<PsiComment>()
        found += leadingComments(function)
        found += PsiTreeUtil.collectElementsOfType(function, PsiComment::class.java).sortedBy { it.textOffset }
        trailingComment(function)?.let { found += it }
        return found.distinct().mapNotNull { cleanComment(it.text) }
    }

    private companion object {
        val UNQUALIFIED_SIDE_CALLS = setOf("println", "print", "delay")
        val LOG_LEVELS =
            setOf("trace", "debug", "info", "warn", "warning", "error", "log", "fine", "v", "d", "i", "w", "e")
        val CONSTANT_FACTORIES = setOf(
            "kotlin.collections.emptyList",
            "kotlin.collections.listOf",
            "kotlin.collections.mutableListOf",
            "kotlin.collections.arrayListOf",
            "kotlin.collections.emptyMap",
            "kotlin.collections.mapOf",
            "kotlin.collections.mutableMapOf",
            "kotlin.collections.emptySet",
            "kotlin.collections.setOf",
            "kotlin.collections.mutableSetOf",
            "kotlin.emptyArray",
            "kotlin.arrayOf",
            "kotlin.sequences.emptySequence",
            "kotlin.sequences.sequenceOf",
            "kotlinx.coroutines.flow.emptyFlow",
            "kotlinx.coroutines.flow.flowOf",
            "kotlin.Result.Companion.success",
            "java.util.Optional.empty",
            "java.util.Collections.emptyList",
            "java.util.Collections.emptyMap",
        )
    }
}

/** Comments directly above [element], with no blank line in between, in source order. */
internal fun leadingComments(element: PsiElement): List<PsiComment> {
    val result = ArrayList<PsiComment>()
    var sibling = element.prevSibling
    while (sibling is PsiComment || (sibling is PsiWhiteSpace && sibling.text.count { it == '\n' } <= 1)) {
        if (sibling is PsiComment) {
            result += sibling
        }

        sibling = sibling.prevSibling
    }

    return result.reversed()
}

/** The comment immediately after [element] on the same line, if any. */
internal fun trailingComment(element: PsiElement): PsiComment? {
    var sibling = element.nextSibling
    while (sibling is PsiWhiteSpace && !sibling.text.contains('\n')) {
        sibling = sibling.nextSibling
    }

    return sibling as? PsiComment
}

/** Comment text without `//`, `/*`, `*/` and leading `*`, on one line. */
internal fun cleanComment(text: String): String? = text
    .removePrefix("//")
    .removePrefix("/*")
    .removeSuffix("*/")
    .lines()
    .joinToString(" ") { it.trim().removePrefix("*").trim() }
    .trim()
    .takeIf { it.isNotEmpty() }
