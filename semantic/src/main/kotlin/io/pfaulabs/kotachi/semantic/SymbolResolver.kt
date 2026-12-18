package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertyAccessorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtSimpleNameExpression

internal data class ResolvedTarget(val key: String, val generated: Boolean)

private data class ProjectKey(val key: String?, val generated: Boolean)

/** Resolves Kotlin Analysis API symbols and call expressions to fact keys. */
internal class SymbolResolver(
    private val sourceIndex: SourceIndex,
    private val keyOfPsi: (KaSession, PsiElement) -> String?,
) {
    fun calleeKey(session: KaSession, call: KtElement): String? {
        return with(session) {
            val symbol = when (call) {
                is KtCallElement -> call.resolveToCall()?.successfulFunctionCallOrNull()?.symbol
                is KtSimpleNameExpression -> call.mainReference.resolveToSymbol()
                else -> null
            } ?: return null

            targetOf(session, symbol)?.key
        }
    }

    /**
     * The fact id a resolved symbol stands for, and whether it was reached through a
     * plugin-generated member. Constructors stand for their class, accessors for their
     * property. Local declarations have no id.
     */
    fun targetOf(session: KaSession, raw: KaSymbol): ResolvedTarget? {
        return with(session) {
            val original = if (raw is KaCallableSymbol) raw.fakeOverrideOriginal else raw
            if (original is KaValueParameterSymbol) {
                val psi = original.psi as? KtParameter ?: return null
                return keyOfPsi(session, psi)?.let { ResolvedTarget(it, generated = false) }
            }

            val symbol = unwrapMemberOwner(original) ?: return null
            val (projectKey, generated) = projectKeyOf(symbol)
            if (projectKey != null) {
                return ResolvedTarget(projectKey, generated)
            }

            val external = when (symbol) {
                is KaClassLikeSymbol -> symbol.classId?.asFqNameString()
                is KaCallableSymbol -> symbol.callableId?.asSingleFqName()?.asString()
                else -> null
            } ?: return null

            ResolvedTarget("$EXT_PREFIX$external", generated)
        }
    }

    private fun KaSession.projectKeyOf(symbol: KaSymbol): ProjectKey {
        var generated = false
        var current: KaSymbol? = symbol
        while (current != null) {
            val psi = current.psi
            if (psi != null) {
                val file = psi.containingFile
                val key = if (file is KtFile && sourceIndex.contains(file)) keyOfPsi(this, psi) else null
                return ProjectKey(key, generated)
            }

            val pluginOrigin =
                current.origin == KaSymbolOrigin.PLUGIN || current.origin == KaSymbolOrigin.SOURCE_MEMBER_GENERATED
            if (!pluginOrigin) {
                break
            }

            generated = true
            current = current.containingDeclaration
        }

        return ProjectKey(null, generated)
    }

    private fun KaSession.unwrapMemberOwner(symbol: KaSymbol): KaSymbol? = when (symbol) {
        is KaConstructorSymbol -> symbol.containingDeclaration
        is KaPropertyAccessorSymbol -> symbol.containingDeclaration
        is KaBackingFieldSymbol -> symbol.owningProperty
        else -> symbol
    }
}
