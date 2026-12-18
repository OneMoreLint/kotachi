package io.pfaulabs.kotachi.detekt

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClassInitializer
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFinallySection
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtSecondaryConstructor

/**
 * An `if` used as a statement keeps every branch in braces, even a one-line `if (done) return`.
 * An `if` whose value is used (`val label = if (one) "file" else "files"`) is an expression and
 * may stay on one line without braces.
 *
 * A statement is an `if` without `else`, one inside a loop body, or one that is not the last
 * expression of its block. The last expression of a lambda or of a branch can be the block's
 * value, so it counts as an expression.
 */
class IfStatementBraces(config: Config) : Rule(config, "An `if` used as a statement has its branches in braces.") {
    override fun visitIfExpression(expression: KtIfExpression) {
        super.visitIfExpression(expression)
        if (isElseIf(expression) || !isStatement(expression)) {
            return
        }

        var current: KtIfExpression? = expression
        while (current != null) {
            current.then?.let { reportUnbraced(it, "if") }
            val elseBranch = current.`else`
            current = elseBranch as? KtIfExpression
            if (elseBranch != null && current == null) {
                reportUnbraced(elseBranch, "else")
            }
        }
    }

    private fun reportUnbraced(branch: KtExpression, keyword: String) {
        if (branch !is KtBlockExpression) {
            report(Finding(Entity.from(branch), "Put this `$keyword` branch in braces: the `if` is a statement."))
        }
    }

    /** `else if` is checked as part of the chain it continues. */
    private fun isElseIf(expression: KtIfExpression): Boolean {
        val container = expression.parent as? KtContainerNodeForControlStructureBody ?: return false
        return (container.parent as? KtIfExpression)?.`else` == expression
    }

    private fun isStatement(expression: KtIfExpression): Boolean {
        if (expression.`else` == null) {
            return true
        }

        val parent = expression.parent
        if (parent is KtContainerNodeForControlStructureBody) {
            return isStatementControlBody(parent)
        }

        if (parent !is KtBlockExpression) {
            return false
        }

        if (parent.statements.lastOrNull() != expression) {
            return true
        }

        // The last expression is the block's value unless the block has no value of its own.
        return when (val owner = parent.parent) {
            is KtNamedFunction,
            is KtPropertyAccessor,
            is KtClassInitializer,
            is KtSecondaryConstructor,
            is KtFinallySection,
            -> true

            is KtContainerNodeForControlStructureBody -> isStatementControlBody(owner)

            else -> false
        }
    }

    private fun isStatementControlBody(container: KtContainerNodeForControlStructureBody): Boolean =
        when (val control = container.parent) {
            is KtLoopExpression -> true
            is KtIfExpression -> isStatement(control)
            else -> false
        }
}
