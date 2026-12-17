package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.util.PsiTreeUtil
import io.pfaulabs.deslop.jvm.scan.ExternalResourceScanner
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertyAccessorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.idea.references.KtSimpleNameReference
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassInitializer
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtCollectionLiteralExpression
import org.jetbrains.kotlin.psi.KtConstructorCalleeExpression
import org.jetbrains.kotlin.psi.KtConstructorDelegationReferenceExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtEnumEntrySuperclassReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFileAnnotationList
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtSuperTypeList
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentName
import org.jetbrains.kotlin.psi.KtWhileExpressionBase
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import java.util.IdentityHashMap
import java.util.TreeSet

private class FileScope(val unit: UnitModel, val generatedFile: Boolean)

/** Second pass over every Kotlin file: resolves references and declaration relations. */
internal class ReferencePass(
    private val walker: FileWalker,
    private val frameBuilder: FrameBuilder,
    private val directives: DirectiveReader,
    private val callClassifier: SemanticCallClassifier,
) {
    private val argumentFlow = ArgumentFlow(walker, frameBuilder)
    private val callArguments = CallArguments(walker)

    fun KaSession.references(file: KtFile) {
        val unit = walker.unitById.getValue(walker.unitOfFile.getValue(file))
        val scope = FileScope(unit, walker.fileFacts.getValue(walker.relPath(file)).isGenerated)
        val directCalls = IdentityHashMap<KtCallExpression, Boolean>() // determinism: lookup only
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    when (element) {
                        is KDoc, is KtPackageDirective -> return

                        is KtImportDirective -> {
                            element.importedReference?.let { imported ->
                                val name = (imported as? KtQualifiedExpression)?.selectorExpression ?: imported
                                (name as? KtSimpleNameExpression)?.let {
                                    reference(it, scope, RefKind.IMPORT, directCalls)
                                }
                            }
                            return
                        }

                        is KtAnnotationEntry -> if (element.parent !is KtFileAnnotationList &&
                            walker.pos(element).toString() !in walker.suppressions
                        ) {
                            with(directives) { suppression(element, "declaration") }
                        }

                        is KtStringTemplateExpression -> recordStringNames(element, walker.stringNames)

                        is KtCallExpression -> {}

                        is KtElement -> if (isReferenceable(element)) {
                            reference(element, scope, null, directCalls)
                        }
                    }

                    super.visitElement(element)
                }

                override fun elementFinished(element: PsiElement) {
                    if (element is KtCallExpression && element !in directCalls) {
                        reference(element, scope, null, directCalls)
                    }
                }
            },
        )
        // Overrides and supertypes need every key, so they are resolved in this pass.
        for ((element, key) in walker.declsByFile[file].orEmpty()) {
            relations(element, key)
        }
    }

    private fun KaSession.relations(element: KtDeclaration, key: String) {
        val decl = walker.decls[key] ?: return
        // A constructor property overrides through its generated property, not its parameter.
        val symbol =
            (element as? KtParameter)?.let { (it.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty }
                ?: element.symbol
        val overrides = (symbol as? KaCallableSymbol)?.directlyOverriddenSymbols
            ?.mapNotNull { with(frameBuilder) { targetOf(it) }?.first }
            ?.toSortedSet()
            .orEmpty()
        val supertypes = supertypesOf(symbol)
        val delegate = (element as? KtProperty)?.delegateExpression
            ?.let { delegateHead(it) }
            ?.let { with(frameBuilder) { calleeKey(it) } }
        if (overrides.isNotEmpty() || supertypes.isNotEmpty() || delegate != null) {
            walker.decls[key] =
                decl.copy(overrides = overrides.toList(), supertypes = supertypes, delegate = delegate)
        }
    }

    private fun KaSession.supertypesOf(symbol: KaSymbol): List<String> =
        (symbol as? KaClassSymbol)?.superTypes?.mapNotNull { type ->
            val classType = type as? KaClassType ?: return@mapNotNull null
            val target = with(frameBuilder) { targetOf(classType.symbol) }?.first ?: return@mapNotNull null
            if (target == "ext|kotlin.Any") {
                return@mapNotNull null
            }

            val args = classType.typeArguments.joinToString(",") { projection(it) }
            if (args.isEmpty()) target else "$target<$args>"
        }?.toSortedSet()?.toList().orEmpty()

    private fun KaSession.projection(projection: KaTypeProjection): String = when (projection) {
        is KaTypeArgumentWithVariance -> with(walker) { render(projection.type) }
        else -> "*"
    }

    private fun KaSession.reference(
        element: KtElement,
        scope: FileScope,
        forcedKind: RefKind?,
        directCalls: MutableMap<KtCallExpression, Boolean>,
    ) {
        val calleeOf = (element as? KtNameReferenceExpression)
            ?.let { it.parent as? KtCallExpression }
            ?.takeIf { it.calleeExpression == element }
        for (reference in element.references) {
            if (reference !is KtReference) {
                continue
            }

            val symbols = try {
                reference.resolveToSymbols()
            } catch (_: IllegalStateException) {
                continue
            }

            if (calleeOf != null && symbols.any { it is KaFunctionSymbol && it !is KaPropertyAccessorSymbol }) {
                directCalls[calleeOf] = true
            }

            for (symbol in symbols) {
                recordReference(element, reference, symbol, scope, forcedKind)
            }
        }
    }

    private fun KaSession.recordReference(
        element: KtElement,
        reference: KtReference,
        symbol: KaSymbol,
        scope: FileScope,
        forcedKind: RefKind?,
    ) {
        // `=`, `+=` and `++` on a property resolve to its setter: the WRITE on its name says it all.
        if (isAccessorSymbol(symbol) && isAssignmentOperator(element)) {
            return
        }

        val (target, viaGenerated) = with(frameBuilder) { targetOf(symbol) } ?: return
        val kind = forcedKind ?: kindOf(element, reference)
        val external = target.startsWith("ext|")
        if (external && kind != RefKind.CALL) {
            return
        }

        val from = if (kind == RefKind.IMPORT) null else enclosingKey(element)
        val flags = referenceFlags(element, scope, viaGenerated, kind)
        classifyIfExternalCall(symbol, kind, external, flags)

        val args = with(callArguments) { arguments(element, symbol, kind, target, from) }
        val frames = if (kind == RefKind.CALL) with(frameBuilder) { frames(element) } else emptyList()
        val (argOf, flowsInto) = with(argumentFlow) { flowOf(element, kind, external, scope.unit.isTest) }
        val statement = removableStatement(element, kind)
        walker.refs += Ref(
            from, target, kind, walker.pos(element), flags.toList(), args, frames, argOf, flowsInto, statement,
        )
    }

    private fun KaSession.classifyIfExternalCall(
        symbol: KaSymbol,
        kind: RefKind,
        external: Boolean,
        flags: MutableSet<String>,
    ) {
        if (external && kind == RefKind.CALL) {
            with(callClassifier) { classifyExternalCall(symbol, "with-args" in flags, flags) }
        }
    }

    private fun removableStatement(element: KtElement, kind: RefKind): Pos? {
        if (kind != RefKind.WRITE) {
            return null
        }

        return (element as? KtSimpleNameExpression)?.let { removableWrite(it) }?.let { walker.pos(it) }
    }

    private fun KaSession.referenceFlags(
        element: KtElement,
        scope: FileScope,
        viaGenerated: Boolean,
        kind: RefKind,
    ): TreeSet<String> {
        val flags = TreeSet<String>()
        if (scope.unit.isTest) {
            flags += "test"
        }

        if (scope.generatedFile || viaGenerated) {
            flags += "generated"
        }

        if (element.parent is KtValueArgumentName) {
            flags += "argument-name"
        }

        val name = element as? KtSimpleNameExpression
        val unary = name?.let { assignmentTarget(it).parent as? KtUnaryExpression }
        if (kind == RefKind.WRITE && unary != null && resultUsed(unary)) {
            flags += "value-used"
        }

        if (kind == RefKind.CALL) {
            callFlags(element, flags)
        }

        return flags
    }

    /** The non-local declaration that owns code at [element]: what keeps the code alive. */
    private fun enclosingKey(element: PsiElement): String? {
        var child: PsiElement = element
        var p: PsiElement? = element.parent
        while (p != null && p !is KtFile) {
            classConstructionOwner(p, child)?.let { return it }
            if (p is KtDeclaration && walker.keyByPsi.containsKey(p)) {
                return walker.keyByPsi[p]
            }

            child = p
            p = p.parent
        }

        return null
    }

    /** Code that runs as part of constructing the enclosing class (`init`, supertypes, property initializers). */
    private fun classConstructionOwner(element: PsiElement, child: PsiElement): String? {
        val ownedByClass = when (element) {
            is KtClassInitializer, is KtSuperTypeList, is KtPrimaryConstructor, is KtSecondaryConstructor -> true

            // Default values of constructor properties run when the class is constructed.
            is KtParameter -> child == element.defaultValue && walker.keyByPsi.containsKey(element)

            is KtProperty -> {
                val initOrDelegate = child == element.initializer || child == element.delegate
                walker.keyByPsi.containsKey(element) && element.parent is KtClassBody && initOrDelegate
            }

            else -> false
        }
        if (!ownedByClass) {
            return null
        }

        return element.getStrictParentOfType<KtClassOrObject>()?.let { walker.keyByPsi[it] }
    }
}

private fun isAccessorSymbol(symbol: KaSymbol): Boolean =
    symbol is KaVariableSymbol || symbol is KaPropertyAccessorSymbol

private fun recordStringNames(element: KtStringTemplateExpression, stringNames: MutableSet<String>) {
    val text = element.entries.joinToString("") { it.text }
    if (!element.hasInterpolation()) {
        if (DOTTED_NAME.matches(text)) {
            stringNames += text.replace('$', '.')
        } else {
            ExternalResourceScanner.scanTextForFqNames(text, stringNames)
        }
    }

    // Source code a test compiles (an annotation processor's test): what it imports.
    SOURCE_IMPORT.findAll(text).forEach { stringNames += it.groupValues[1] }
}

/** Non-KDoc PSI elements that can carry a [KtReference] (excluding `KtLabelReferenceExpression`, local jumps only). */
private fun isReferenceable(element: PsiElement): Boolean = when (element) {
    is KtNameReferenceExpression,
    is KtOperationReferenceExpression,
    is KtArrayAccessExpression,
    is KtValueArgument,
    is KtDestructuringDeclarationEntry,
    is KtForExpression,
    is KtPropertyDelegate,
    is KtCollectionLiteralExpression,
    is KtConstructorDelegationReferenceExpression,
    is KtEnumEntrySuperclassReferenceExpression,
    -> true

    else -> false
}

/** The innermost call of `option("--x").int().default(1)` or `parser.option(...)`. */
private fun delegateHead(expression: KtExpression): KtCallExpression? {
    var current: KtExpression? = expression
    var head: KtCallExpression? = null
    while (current != null) {
        current = when (current) {
            is KtCallExpression -> {
                head = current
                null
            }

            is KtQualifiedExpression -> {
                (current.selectorExpression as? KtCallExpression)?.let { head = it }
                current.receiverExpression
            }

            else -> null
        }
    }

    return head
}

private fun kindOf(element: KtElement, reference: KtReference): RefKind {
    if (reference !is KtSimpleNameReference) {
        return if (element is KtPropertyDelegate || element.parent is KtPropertyDelegate) {
            RefKind.DELEGATE
        } else {
            RefKind.OPERATOR
        }
    }

    val name = element as? KtSimpleNameExpression ?: return RefKind.READ
    if (name is KtOperationReferenceExpression) {
        return RefKind.OPERATOR
    }

    return when (val parent = name.parent) {
        is KtUserType -> userTypeKind(parent)

        is KtCallableReferenceExpression ->
            if (parent.callableReference == name) RefKind.CALLABLE_REF else RefKind.READ

        is KtCallExpression -> if (parent.calleeExpression == name) RefKind.CALL else RefKind.READ

        else -> if (isWrite(name)) RefKind.WRITE else RefKind.READ
    }
}

private fun userTypeKind(parent: KtUserType): RefKind {
    val typeRef = parent.getStrictParentOfType<KtTypeReference>()
    return when {
        typeRef?.parent is KtConstructorCalleeExpression &&
            typeRef.parent.parent is KtAnnotationEntry -> RefKind.ANNOTATION

        typeRef?.getStrictParentOfType<KtSuperTypeList>() != null &&
            typeRef.getStrictParentOfType<KtCallExpression>() == null -> RefKind.SUPERTYPE

        else -> RefKind.TYPE
    }
}

/**
 * `with-args`: the call is given value arguments (`Instant.now(clock)` against `Instant.now()`).
 * `polling`: the call is inside a `while`/`do-while` loop, a `for` loop that `break`s, or a
 * `repeat` that `return`s (lambdas in between included).
 */
private fun callFlags(element: KtElement, flags: MutableSet<String>) {
    val call = element.parent as? KtCallExpression ?: return
    if (call.calleeExpression != element) {
        return
    }

    if (call.valueArguments.isNotEmpty()) {
        flags += "with-args"
    }

    if (isPolling(call)) {
        flags += "polling"
    }
}

/** The walk up from a call stops at its declaration; a lambda is a declaration too, but not where it stops. */
private fun endsWalk(element: PsiElement): Boolean =
    element is KtFile || (element is KtDeclaration && element !is KtFunctionLiteral)

/** A `repeat { }` body that can stop the loop by returning from its enclosing function. */
private fun returnsOut(body: KtFunctionLiteral): Boolean {
    val call = body.getStrictParentOfType<KtCallExpression>() ?: return false
    if (call.calleeExpression?.text != "repeat") {
        return false
    }

    val enclosingFun = body.getStrictParentOfType<KtNamedFunction>()
    return PsiTreeUtil.findChildrenOfType(body, KtReturnExpression::class.java).any { exit ->
        if (exit.getStrictParentOfType<KtNamedFunction>() != enclosingFun) {
            false
        } else {
            val label = exit.getLabelName()
            label == null || (enclosingFun?.name != null && label == enclosingFun.name)
        }
    }
}

/** A `for` loop that can stop early: it waits for a condition, as a `while` loop does. */
private fun breaksOut(loop: KtForExpression): Boolean =
    PsiTreeUtil.findChildrenOfType(loop.body, KtBreakExpression::class.java).any { exit ->
        val label = exit.getLabelName()
        if (label == null) {
            exit.getStrictParentOfType<KtLoopExpression>() == loop
        } else {
            (loop.parent as? KtLabeledExpression)?.getLabelName() == label
        }
    }

/**
 * In a loop that waits for a condition: a `while`, a `for` that `break`s, a `repeat` that returns.
 * Lambdas in between do not matter: `while (!ready) withContext(IO) { sleep(5) }` still polls.
 */
private fun isPolling(call: KtCallExpression): Boolean {
    var p = call.parent
    while (p != null && !endsWalk(p)) {
        val loopBody = when (p) {
            is KtWhileExpressionBase -> p.body
            is KtForExpression -> p.body.takeIf { breaksOut(p) }
            else -> null
        }
        if (loopBody != null && PsiTreeUtil.isAncestor(loopBody, call, false)) {
            return true
        }

        if (p is KtFunctionLiteral && returnsOut(p)) {
            return true
        }

        p = p.parent
    }

    return false
}
