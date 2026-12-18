package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtEscapeStringTemplateEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtSimpleNameStringTemplateEntry
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

// Assignments to properties and variables, as the reference pass records them.

private val INCREMENT_TOKENS = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)

/** Walks up through enclosing [KtParenthesizedExpression]s and returns the outermost one (or [expression]). */
internal fun outermostParenthesized(expression: KtExpression): KtExpression {
    var current = expression
    while (true) {
        val parent = current.parent as? KtParenthesizedExpression ?: return current
        current = parent
    }
}

/**
 * Whether [expression]'s value is used. The last expression of a lambda is the lambda's result,
 * which counts only if the call it is passed to has its own result used: `synchronized(lock) { hits++ }`
 * as a statement throws the count away.
 */
internal fun KaSession.resultUsed(expression: KtExpression): Boolean {
    if (!expression.isUsedAsExpression) {
        return false
    }

    val block = expression.parent as? KtBlockExpression
    val lambda = (block?.parent as? KtFunctionLiteral)?.parent as? KtLambdaExpression
    if (lambda == null || block.statements.lastOrNull() != expression) {
        return true
    }

    val argument = lambda.parent as? KtValueArgument
    val call = (argument?.parent as? KtValueArgumentList)?.parent as? KtCallExpression
        ?: argument?.parent as? KtCallExpression
        ?: return true

    return resultUsed(call.getQualifiedExpressionForSelectorOrThis())
}

internal fun assignmentTarget(name: KtSimpleNameExpression): KtExpression {
    val parent = name.parent
    val qualified = parent is KtQualifiedExpression && parent.selectorExpression == name
    val target: KtExpression = if (qualified) parent else name
    return outermostParenthesized(target)
}

internal fun isWrite(name: KtSimpleNameExpression): Boolean {
    val target = assignmentTarget(name)
    val parent = target.parent
    if (parent is KtBinaryExpression && parent.left == target &&
        parent.operationToken in KtTokens.ALL_ASSIGNMENTS
    ) {
        return true
    }

    return parent is KtUnaryExpression && parent.operationToken in INCREMENT_TOKENS
}

internal fun isAssignmentOperator(element: KtElement): Boolean {
    val operation = element as? KtOperationReferenceExpression ?: return false
    val parent = operation.parent
    return (parent is KtBinaryExpression && parent.operationToken in KtTokens.ALL_ASSIGNMENTS) ||
        (parent is KtUnaryExpression && parent.operationToken in INCREMENT_TOKENS)
}

/**
 * An expression that only reads: a constant, a string of constants and names, a name, `this`, or a chain of
 * names (`Mode.FAST`). A call, an operator or a lambda may do anything, so none of them is pure.
 */
internal fun isPure(expression: KtExpression?): Boolean = when (expression) {
    is KtConstantExpression, is KtThisExpression, is KtSimpleNameExpression -> true

    is KtStringTemplateExpression -> expression.entries.all {
        it is KtLiteralStringTemplateEntry || it is KtEscapeStringTemplateEntry || it is KtSimpleNameStringTemplateEntry
    }

    is KtParenthesizedExpression -> isPure(expression.expression)

    is KtPrefixExpression ->
        expression.operationToken == KtTokens.MINUS && expression.baseExpression is KtConstantExpression

    is KtDotQualifiedExpression -> isPure(expression.receiverExpression) &&
        expression.selectorExpression is KtSimpleNameExpression

    else -> false
}

/**
 * The statement that writes through [name] (`x = 1`, `this.x += 2`, `x++`), if deleting it deletes only the
 * write: it stands alone in a block, is not a lambda's result, and reads only pure expressions.
 */
internal fun removableWrite(name: KtSimpleNameExpression): KtExpression? {
    val target = assignmentTarget(name)
    val statement = target.parent as? KtExpression ?: return null
    val pure = when (statement) {
        is KtBinaryExpression ->
            statement.left == target && statement.operationToken in KtTokens.ALL_ASSIGNMENTS &&
                isPure(statement.right)

        is KtUnaryExpression -> statement.operationToken in INCREMENT_TOKENS

        else -> false
    }
    val receiverPure = (target as? KtQualifiedExpression)?.let { isPure(it.receiverExpression) } ?: true
    val block = statement.parent as? KtBlockExpression ?: return null
    val lambdaResult = block.parent is KtFunctionLiteral && block.statements.lastOrNull() == statement
    return statement.takeIf { pure && receiverPure && !lambdaResult }
}

/** The `if (x == null) ...` without `else`, a statement of its own in a block, whose condition is [comparison]. */
internal fun deadGuard(comparison: PsiElement): KtIfExpression? {
    val binary = comparison as? KtBinaryExpression ?: return null
    if (binary.operationToken != KtTokens.EQEQ && binary.operationToken != KtTokens.EQEQEQ) {
        return null
    }

    val condition = outermostParenthesized(binary)
    val container = condition.parent as? KtContainerNode ?: return null
    val statement = container.parent as? KtIfExpression ?: return null
    val inBlock = statement.parent is KtBlockExpression && statement.parent.parent !is KtFunctionLiteral
    return statement.takeIf { it.condition == condition && it.`else` == null && inBlock }
}
