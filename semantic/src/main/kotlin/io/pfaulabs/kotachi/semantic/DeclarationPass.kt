package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaImplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassInitializer
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFileAnnotationList
import org.jetbrains.kotlin.psi.KtImportList
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParameterList
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtSuperTypeList
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isExpectDeclaration
import java.util.TreeSet

/** Meta-annotations of annotations that only say who may use a declaration. */
private val USE_MARKERS = setOf("kotlin.RequiresOptIn", "kotlin.DslMarker")

/** An opt-in or DSL marker: an annotation that restricts who may use a declaration. */
private fun KaSession.isUseMarker(annotation: ClassId): Boolean {
    val marks = findClass(annotation)?.annotations ?: return false
    return marks.any { it.classId?.asFqNameString() in USE_MARKERS }
}

/** First pass over every Kotlin file: records file facts, suppressions, directives and declarations. */
internal class DeclarationPass(private val walker: FileWalker, private val directives: DirectiveReader) {
    fun KaSession.declarations(file: KtFile) {
        val unitId = walker.unitOfFile.getValue(file)
        val unit = walker.unitById.getValue(unitId)
        walker.fileFacts[walker.relPath(file)] = directives.buildFileFacts(file, unitId, unit)
        for (entry in file.fileAnnotationList?.annotationEntries.orEmpty()) {
            with(directives) { suppression(entry, "file") }
        }

        val fileDecls = ArrayList<Pair<KtDeclaration, String>>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    if (element is KDoc || element is KtPackageDirective || element is KtImportList) {
                        return
                    }

                    if (element is KtAnnotationEntry && element.parent !is KtFileAnnotationList) {
                        with(directives) { suppression(element, "declaration") }
                        return
                    }

                    if (element is KtDeclaration && isNonLocal(element)) {
                        declaration(element, unitId, fileDecls)
                    }

                    if (isBodyLeaf(element)) {
                        if (element is KtAnnotated) {
                            for (entry in element.annotationEntries) {
                                with(directives) { suppression(entry, "declaration") }
                            }
                        }

                        return
                    }

                    super.visitElement(element)
                }
            },
        )
        if (fileDecls.isNotEmpty()) {
            walker.declsByFile[file] = fileDecls
        }
    }

    private fun KaSession.declaration(
        element: KtDeclaration,
        unitId: String,
        fileDecls: MutableList<Pair<KtDeclaration, String>>,
    ) {
        val (kind, symbol) = resolveDeclaration(element) ?: return
        val key = declarationKey(element, kind, symbol, unitId)
        // An `expect` declaration shares its key with the `actual` the compilation pairs it with: that one is the
        // declaration, and uses of the `expect` count for it.
        if (element.isExpectDeclaration()) {
            walker.keyByPsi[element] = key
            fileDecls += element to key
            return
        }

        // Keys must never collide: two declarations under one key would merge their facts.
        walker.decls[key]?.let { other ->
            throw IllegalStateException("declaration key collision: $key for ${walker.pos(element)} and ${other.pos}")
        }
        walker.keyByPsi[element] = key
        fileDecls += element to key
        val parentDecl = parentDeclaration(element)
        val name = element.name ?: "<anonymous>"
        walker.decls[key] = Decl(
            key = key,
            kind = kind,
            name = name,
            fqName = fqNameOf(symbol, name),
            unit = unitId,
            parent = parentDecl?.let { walker.keyByPsi[it] },
            pos = walker.namePos(element),
            extent = walker.pos(element).takeIf { element !is KtParameter },
            visibility = symbol.visibility.name.lowercase(),
            modality = symbol.modality.name.lowercase(),
            flags = flags(element, symbol),
            annotations = annotations(element, symbol),
            params = valueParamsOf(soleConstructor(element) ?: symbol),
            receiver = receiverOf(element, symbol),
            returnType = (symbol as? KaCallableSymbol)?.returnType?.let { with(walker) { render(it) } },
            suppressedBy = directives.effectiveSuppressions(element),
        )
        if (element is KtNamedFunction) {
            walker.stubReader.read(this, element, key)?.let { walker.stubs[key] = it }
        }
    }

    /** Computes the declaration key for a declaration in a clean (cached) unit on demand. */
    internal fun KaSession.keyOfCleanDeclaration(element: KtDeclaration, unitId: String): String? {
        if (!isNonLocal(element)) {
            return null
        }

        val (kind, symbol) = resolveDeclaration(element) ?: return null
        return declarationKey(element, kind, symbol, unitId)
    }

    private fun KaSession.resolveDeclaration(element: KtDeclaration): Pair<DeclKind, KaDeclarationSymbol>? =
        when (element) {
            is KtEnumEntry -> DeclKind.ENUM_ENTRY to element.symbol

            is KtClassOrObject -> classKind(element) to element.symbol

            is KtNamedFunction -> DeclKind.FUN to element.symbol

            is KtProperty -> DeclKind.PROPERTY to element.symbol

            // A constructor property is keyed and described by its generated property.
            is KtParameter ->
                if (isConstructorProperty(element)) {
                    (element.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty?.let {
                        DeclKind.PROPERTY to it
                    }
                } else {
                    null
                }

            is KtTypeAlias -> DeclKind.TYPEALIAS to element.symbol

            else -> null
        }

    private fun KaSession.receiverOf(element: KtDeclaration, symbol: KaDeclarationSymbol): Param? {
        val reference = (element as? KtNamedFunction)?.receiverTypeReference ?: return null
        val type = (symbol as? KaCallableSymbol)?.receiverParameter?.returnType ?: return null
        val pos = walker.pos(reference)
        return Param("this", with(walker) { render(type) }, type.isMarkedNullable, false, false, pos, typePos = pos)
    }

    private fun KaSession.valueParamsOf(symbol: KaDeclarationSymbol): List<Param> =
        (symbol as? KaFunctionSymbol)?.valueParameters.orEmpty().mapNotNull { parameter ->
            val psi = parameter.psi as? KtParameter ?: return@mapNotNull null
            Param(
                name = parameter.name.asString(),
                type = with(walker) { render(parameter.returnType) },
                nullable = parameter.returnType.isMarkedNullable,
                hasDefault = parameter.hasDefaultValue,
                isVararg = parameter.isVararg,
                pos = walker.pos(psi),
                typePos = psi.typeReference?.let { walker.pos(it) },
                defaultPos = psi.defaultValue?.let { walker.pos(it) },
            )
        }

    /**
     * Annotations of the declaration, of a property's backing field (`@Transient`, `@field:Inject`) and of a
     * constructor property's parameter (`@param:Json`). Opt-in markers (`@ExperimentalMaterial3Api`) and DSL
     * markers are left out: they restrict who may use a declaration, and nothing reads them at run time.
     */
    private fun KaSession.annotations(element: KtDeclaration, symbol: KaDeclarationSymbol): List<String> {
        val owners = listOfNotNull(
            symbol,
            (symbol as? KaPropertySymbol)?.backingFieldSymbol,
            (element as? KtParameter)?.symbol,
        )

        return owners.flatMap { owner -> owner.annotations.mapNotNull { it.classId } }
            .filterNot { isUseMarker(it) }
            .map { it.asFqNameString() }
            .sorted()
            .distinct()
    }

    /**
     * `<unit>|<kind>|<fq name><signature>`, unique within the program and the same for the
     * same code in any compilation:
     * - functions carry type parameters with bounds, receiver and parameter types, so
     *   overloads (also those that differ only in bounds) stay apart;
     * - file-private top-level declarations and `main` functions, which may repeat their
     *   name in other files of the package, carry `@<file>`;
     * - members of enum entry bodies, which have no fq name, hang off their parent's key.
     */
    private fun KaSession.declarationKey(
        element: KtDeclaration,
        kind: DeclKind,
        symbol: KaDeclarationSymbol,
        unitId: String,
    ): String {
        val tag = kindTag(kind)
        val id = when (symbol) {
            is KaClassLikeSymbol -> symbol.classId?.asFqNameString()
            is KaCallableSymbol -> symbol.callableId?.asSingleFqName()?.asString()
            else -> null
        }
        val signature = signatureOf(symbol)
        if (id == null) {
            val parent = parentDeclaration(element)?.let { walker.keyOfPsi(this, it) }
                ?: "$unitId|${walker.relPath(element.containingKtFile)}"
            return "$parent/$tag|${element.name ?: "<anonymous>"}$signature"
        }

        val topLevel = element.parent is KtFile
        val isMain = element is KtNamedFunction && element.name == "main"
        val filePrivate = topLevel && (element.hasModifier(KtTokens.PRIVATE_KEYWORD) || isMain)
        val file = if (filePrivate) "@${walker.relPath(element.containingKtFile)}" else ""

        return "$unitId|$tag|$id$signature$file"
    }

    private fun KaSession.signatureOf(symbol: KaDeclarationSymbol): String = with(walker) {
        when (symbol) {
            is KaFunctionSymbol -> {
                val typeParameters =
                    symbol.typeParameters.takeIf { it.isNotEmpty() }?.joinToString(",", "<", ">") { parameter ->
                        val bounds = parameter.upperBounds.map { render(it) }.filter { it != "kotlin.Any?" }
                        if (bounds.isEmpty()) {
                            parameter.name.asString()
                        } else {
                            "${parameter.name.asString()}:${bounds.joinToString("&")}"
                        }
                    }.orEmpty()
                val receiver = symbol.receiverParameter?.returnType?.let { "[${render(it)}]" }.orEmpty()
                val params = symbol.valueParameters.joinToString(",") {
                    (if (it.isVararg) "vararg " else "") + render(it.returnType)
                }
                "$typeParameters$receiver($params)"
            }

            is KaCallableSymbol -> symbol.receiverParameter?.returnType?.let { "[${render(it)}]" }.orEmpty()

            else -> ""
        }
    }

    private fun KaSession.flags(element: KtDeclaration, symbol: KaDeclarationSymbol): List<String> {
        val flags = TreeSet<String>()
        for ((token, flag) in DECLARATION_MODIFIER_FLAGS) {
            if (element.hasModifier(token)) {
                flags += flag
            }
        }

        if (element is KtParameter) {
            flags += "ctor-property"
            if (element.isMutable) {
                flags += "var"
            }
        }

        if ((element as? KtCallableDeclaration)?.receiverTypeReference != null) {
            flags += "extension"
        }

        if (element is KtProperty) {
            flags += propertyFlags(element)
        }

        if (element is KtNamedFunction && isMain(element, symbol)) {
            flags += "main"
        }

        if (symbol is KaCallableSymbol && symbol.callableId?.classId == null) {
            flags += "top-level"
        }

        return flags.toList()
    }

    private fun KaSession.isMain(function: KtNamedFunction, symbol: KaDeclarationSymbol): Boolean {
        if (function.name != "main" || function.receiverTypeReference != null) {
            return false
        }

        val params = (symbol as KaFunctionSymbol).valueParameters
        val single = params.singleOrNull()?.let { with(walker) { render(it.returnType) } }
        val okParams =
            params.isEmpty() || single in MAIN_ARRAYS || (single == "kotlin.String" && params[0].isVararg)
        if (!okParams) {
            return false
        }

        val owner = function.parent?.parent
        val jvmStatic = symbol.annotations.any { it.classId?.asFqNameString() == "kotlin.jvm.JvmStatic" }
        return function.parent is KtFile || (owner is KtObjectDeclaration && jvmStatic)
    }
}

/** The primary constructor of a class that has no secondary one: every construction calls it. */
private fun KaSession.soleConstructor(element: KtDeclaration): KaDeclarationSymbol? =
    (element as? KtClass)?.takeIf { it.secondaryConstructors.isEmpty() }?.primaryConstructor?.symbol

private fun KaSession.propertyFlags(property: KtProperty): List<String> = listOfNotNull(
    "initializer".takeIf { property.hasDelegate() || property.hasInitializer() },
    "var".takeIf { property.isVar },
    "delegated".takeIf { property.hasDelegate() },
    "custom-getter".takeIf { property.getter?.hasBody() == true },
    "custom-setter".takeIf { property.setter?.hasBody() == true },
    "registers-itself".takeIf { registersItself(property) },
    // No initializer, or one with no effects: deleting the property deletes nothing else.
    "pure-initializer".takeIf {
        !property.hasDelegate() && (!property.hasInitializer() || isPure(property.initializer))
    },
)

private fun KaSession.classKind(element: KtClassOrObject): DeclKind =
    when ((element.symbol as KaClassSymbol).classKind) {
        KaClassKind.INTERFACE -> DeclKind.INTERFACE
        KaClassKind.ENUM_CLASS -> DeclKind.ENUM_CLASS
        KaClassKind.ANNOTATION_CLASS -> DeclKind.ANNOTATION_CLASS
        KaClassKind.COMPANION_OBJECT -> DeclKind.COMPANION
        KaClassKind.OBJECT -> DeclKind.OBJECT
        else -> DeclKind.CLASS
    }

/**
 * The property's initializer starts with a call to an inherited member on the implicit
 * `this`, as table and schema DSLs register columns and indexes: `val byName = index(...)`,
 * `val name = varchar("name", 50).nullable()`.
 */
private fun KaSession.registersItself(property: KtProperty): Boolean {
    val owner = property.getStrictParentOfType<KtClassOrObject>() ?: return false
    if (property.isLocal) {
        return false
    }

    var expression: KtExpression = property.initializer ?: return false
    while (expression is KtDotQualifiedExpression) {
        expression = expression.receiverExpression
    }

    val call = expression as? KtCallExpression ?: return false
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return false
    if (resolved.dispatchReceiver !is KaImplicitReceiverValue) {
        return false
    }

    val calleeOwner = resolved.symbol.containingDeclaration
    return calleeOwner != null && calleeOwner != owner.symbol
}

private fun fqNameOf(symbol: KaDeclarationSymbol, fallback: String): String = when (symbol) {
    is KaClassLikeSymbol -> symbol.classId?.asFqNameString() ?: fallback
    is KaCallableSymbol -> symbol.callableId?.asSingleFqName()?.asString() ?: fallback
    else -> fallback
}

private fun kindTag(kind: DeclKind): String = when (kind) {
    DeclKind.FUN -> "fun"
    DeclKind.PROPERTY -> "prop"
    DeclKind.TYPEALIAS -> "alias"
    DeclKind.ENUM_ENTRY -> "entry"
    else -> "class"
}

private fun parentDeclaration(element: KtDeclaration): KtDeclaration? {
    var p = element.parent
    while (p != null && p !is KtFile) {
        if (p is KtClassOrObject) {
            return p
        }

        p = p.parent
    }

    return null
}

/** Elements whose subtree cannot contain a non-local declaration (expression-level `@Suppress` runs in pass 2). */
private fun isBodyLeaf(element: PsiElement): Boolean = when (element) {
    is KtNamedFunction,
    is KtProperty,
    is KtSecondaryConstructor,
    is KtClassInitializer,
    is KtSuperTypeList,
    is KtTypeAlias,
    is KtParameter,
    -> true

    else -> false
}

private fun isConstructorProperty(parameter: KtParameter): Boolean =
    parameter.hasValOrVar() && parameter.parent?.parent is KtPrimaryConstructor

private fun isNonLocal(declaration: KtDeclaration): Boolean {
    if (declaration is KtParameter && !isConstructorProperty(declaration)) {
        return false
    }

    if (declaration is KtObjectDeclaration && declaration.isObjectLiteral()) {
        return false
    }

    var p = declaration.parent
    while (p != null && p !is KtFile) {
        when (p) {
            is KtClassBody, is KtParameterList, is KtPrimaryConstructor, is KtClass -> {}

            is KtObjectDeclaration -> if (p.isObjectLiteral()) {
                return false
            }

            else -> return false
        }

        p = p.parent
    }

    return p is KtFile
}

/** Parameter types of a JVM `main`: `Array<String>` and `vararg args: String`. */
private val MAIN_ARRAYS = setOf("kotlin.Array<kotlin.String>", "kotlin.Array<out kotlin.String>")

private val DECLARATION_MODIFIER_FLAGS = mapOf(
    KtTokens.OVERRIDE_KEYWORD to "override",
    KtTokens.SUSPEND_KEYWORD to "suspend",
    KtTokens.OPERATOR_KEYWORD to "operator",
    KtTokens.INFIX_KEYWORD to "infix",
    KtTokens.INLINE_KEYWORD to "inline",
    KtTokens.CONST_KEYWORD to "const",
    KtTokens.LATEINIT_KEYWORD to "lateinit",
    KtTokens.DATA_KEYWORD to "data",
    KtTokens.SEALED_KEYWORD to "sealed",
    KtTokens.ABSTRACT_KEYWORD to "abstract",
    KtTokens.OPEN_KEYWORD to "open",
    KtTokens.VALUE_KEYWORD to "value",
    KtTokens.FUN_KEYWORD to "fun-interface",
    KtTokens.EXPECT_KEYWORD to "expect",
    KtTokens.ACTUAL_KEYWORD to "actual",
    KtTokens.EXTERNAL_KEYWORD to "external",
)
