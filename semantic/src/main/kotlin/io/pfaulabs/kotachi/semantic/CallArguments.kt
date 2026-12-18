package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaExplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtPsiUtil

/** [Ref.args] of a call to a project function or constructor. */
internal class CallArguments(
    private val sourceIndex: SourceIndex,
    private val decls: Map<String, Decl>,
    private val keyByPsi: Map<PsiElement, String>,
) {
    /**
     * The arguments a call at [element] to a project function or constructor passes, by parameter;
     * [from] is the declaration the call is in.
     */
    fun arguments(session: KaSession, element: KtElement, symbol: KaSymbol, target: String, from: String?): List<Arg> {
        return with(session) {
            val decl = decls[target] ?: return emptyList()
            if (decl.receiver?.nullable != true && decl.params.none { it.nullable }) {
                return emptyList()
            }

            val call = element.parent as? KtCallElement ?: return emptyList()
            val function = symbol as? KaFunctionSymbol ?: return emptyList()
            val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return emptyList()
            val parameters = function.valueParameters
            val args = ArrayList<Arg>()
            receiverArgument(resolved, from)?.let { args += it }
            for ((expression, signature) in resolved.valueArgumentMapping) {
                val index = parameters.indexOfFirst { it.name == signature.symbol.name }
                if (index < 0) {
                    continue
                }

                val type = expression.expressionType
                val bare = KtPsiUtil.safeDeparenthesize(expression)
                val nullLiteral = (bare as? KtConstantExpression)?.text == "null"
                val argPos = sourceIndex.pos(expression)
                args += Arg(index, admitsNull(type), nullLiteral, argPos, forwarded(expression, from))
            }

            args.sortedWith(compareBy({ it.param }, { it.pos }))
        }
    }

    /** The extension receiver, as `x` in `x.f()`; `x?.f()` never passes null, and an implicit one has no position. */
    private fun KaSession.receiverArgument(call: KaFunctionCall<*>, from: String?): Arg? {
        val receiver = call.extensionReceiver as? KaExplicitReceiverValue ?: return null
        val nullable = !receiver.isSafeNavigation && admitsNull(receiver.type)
        val expression = receiver.expression
        return Arg(RECEIVER_ARG, nullable, false, sourceIndex.pos(expression), forwarded(expression, from))
    }

    private fun KaSession.admitsNull(type: KaType?): Boolean = type == null || type is KaFlexibleType || type.isNullable

    /** [Arg.forwards]: [expression] is a parameter of [from] itself, passed on as it is. */
    private fun KaSession.forwarded(expression: KtExpression, from: String?): Int? {
        val name = KtPsiUtil.safeDeparenthesize(expression) as? KtNameReferenceExpression ?: return null
        val parameter = name.mainReference.resolveToSymbol() as? KaValueParameterSymbol ?: return null
        val psi = parameter.psi as? KtParameter ?: return null
        val owner = psi.ownerFunction ?: return null
        val ownerKey = if (owner is KtPrimaryConstructor) {
            keyByPsi[owner.getContainingClassOrObject()]
        } else {
            keyByPsi[owner]
        }

        return owner.valueParameters.indexOf(psi).takeIf { ownerKey != null && ownerKey == from }
    }
}
