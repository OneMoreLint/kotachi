package io.github.onemorelint.kotachi.semantic

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

// Assignments to properties and variables, as the reference pass records them.

private val INCREMENT_TOKENS = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)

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
    var target: KtExpression = name
    val parent = name.parent
    if (parent is KtQualifiedExpression && parent.selectorExpression == name) {
        target = parent
    }

    while (target.parent is KtParenthesizedExpression) {
        target = target.parent as KtExpression
    }

    return target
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
