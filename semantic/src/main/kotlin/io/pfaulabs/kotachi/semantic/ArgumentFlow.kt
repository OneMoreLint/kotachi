package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeArgumentList
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import java.util.IdentityHashMap

internal data class ArgFlow(val argOf: String?, val flowsInto: List<String>)

/** The calls a reference's value flows into: [Ref.argOf] and [Ref.flowsInto]. */
internal class ArgumentFlow(private val symbolResolver: SymbolResolver) {
    private val argumentCallCache = IdentityHashMap<KtElement, String>() // determinism: lookup only

    /** [Ref.argOf] and [Ref.flowsInto] of a reference of [kind] at [element]. */
    fun flowOf(session: KaSession, element: KtElement, kind: RefKind, external: Boolean, isTest: Boolean): ArgFlow =
        with(session) {
            val testExternalCall = external && kind == RefKind.CALL && isTest
            val argOf = if (!external || testExternalCall) argumentOf(element, kind) else null
            val flowsInto = if (testExternalCall) flowsInto(element) else emptyList()
            ArgFlow(argOf, flowsInto)
        }

    /**
     * The function whose argument contains [element], within the same declaration: the call
     * the value flows into directly, as in `assertTrue(System.nanoTime() - start < 100)` or
     * `elapsed shouldBeLessThan 100`.
     */
    private fun KaSession.argumentOf(element: KtElement, kind: RefKind): String? {
        if (kind == RefKind.IMPORT) {
            return null
        }

        var child: PsiElement = element
        var p: PsiElement? = element.parent
        while (p != null && p !is KtFile) {
            if (p is KtDeclaration && p !is KtFunctionLiteral) {
                return null
            }

            val call = argumentCall(p, child)
            if (call != null) {
                return calleeKeyOf(call)
            }

            child = p
            p = p.parent
        }

        return null
    }

    /**
     * Every call [element]'s value flows into within its statement, innermost first: as an argument,
     * through operators and nested calls (`assertThat(Duration.ofNanos(System.nanoTime() - start))`), or as a
     * receiver (`Instant.now().plus(ttl)`). A call it is an argument of also brings the calls its receiver chain
     * is built from, as `assertThat(x)` in `assertThat(x).isAfter(Instant.now())`.
     */
    private fun KaSession.flowsInto(element: KtElement): List<String> {
        val calls = ArrayList<KtElement>()
        var child: PsiElement = element
        var p: PsiElement? = element.parent
        while (p != null && !endsStatement(p)) {
            val call = argumentCall(p, child)
            if (call != null) {
                calls += call
                calls += receiverCalls(call)
            } else if (p is KtQualifiedExpression && child == p.receiverExpression) {
                (p.selectorExpression as? KtCallExpression)?.let { calls += it }
            }

            child = p
            p = p.parent
        }

        return calls.mapNotNull { calleeKeyOf(it) }
    }

    private fun endsStatement(p: PsiElement): Boolean = p is KtBlockExpression || p is KtDeclaration || p is KtFile

    /** The call whose argument [child] is, as an element directly under [p]. */
    private fun argumentCall(p: PsiElement, child: PsiElement): KtElement? = when {
        p is KtValueArgument && child == p.getArgumentExpression() ->
            (p.parent as? KtValueArgumentList)?.parent as? KtCallElement ?: p.parent as? KtCallElement

        p is KtBinaryExpression ->
            p.operationReference.takeIf { child != it && p.operationToken == KtTokens.IDENTIFIER }

        p is KtTypeArgumentList -> p.parent as? KtCallElement

        else -> null
    }

    /** The calls in [call]'s receiver chain, nearest first: `isNotNull()` and `assertThat(x)` for `isAfter(…)`. */
    private fun receiverCalls(call: KtElement): List<KtCallExpression> {
        val qualified = call.parent as? KtQualifiedExpression
        if (qualified?.selectorExpression != call) {
            return emptyList()
        }

        val calls = ArrayList<KtCallExpression>()
        var receiver: KtExpression? = qualified.receiverExpression
        while (receiver != null) {
            receiver = when (receiver) {
                is KtQualifiedExpression -> {
                    (receiver.selectorExpression as? KtCallExpression)?.let { calls += it }
                    receiver.receiverExpression
                }

                is KtCallExpression -> {
                    calls += receiver
                    null
                }

                else -> null
            }
        }

        return calls
    }

    private fun KaSession.calleeKeyOf(call: KtElement): String? =
        argumentCallCache.getOrPut(call) { symbolResolver.calleeKey(this, call).orEmpty() }.ifEmpty { null }
}
