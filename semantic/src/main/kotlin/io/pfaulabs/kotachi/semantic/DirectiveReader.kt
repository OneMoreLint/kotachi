package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtCollectionLiteralExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFileAnnotationList
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import java.util.IdentityHashMap
import java.util.TreeSet

/** Reads `@Suppress` annotations, `kotachi-ignore` directives and per-file metadata. */
internal class DirectiveReader(
    private val sourceIndex: SourceIndex,
    private val suppressions: MutableMap<String, Suppression>,
) {
    /** Maps visited annotation entries to their [Suppression.id], or `""` when checked and not a suppression. */
    private val suppressionIdByEntry = IdentityHashMap<KtAnnotationEntry, String>() // determinism: lookup only

    fun buildFileFacts(file: KtFile, unitId: String, unit: UnitModel): FileFacts {
        val path = sourceIndex.relPath(file)
        return FileFacts(
            path = path,
            unit = unitId,
            packageName = file.packageFqName.asString(),
            isGenerated = isGenerated(path, file, unit),
            directives = directives(file),
            codeLines = codeLines(file),
        )
    }

    fun recordSuppression(session: KaSession, entry: KtAnnotationEntry, scope: String) {
        if (suppressionIdByEntry.containsKey(entry)) {
            return
        }

        val classId = with(session) {
            entry.typeReference?.type?.let { (it as? KaClassType)?.classId?.asFqNameString() }
        }
        if (classId != "kotlin.Suppress" && classId != "java.lang.SuppressWarnings") {
            suppressionIdByEntry[entry] = ""
            return
        }

        val ids = entry.valueArguments.flatMap { argument ->
            val expression = argument.getArgumentExpression() ?: return@flatMap emptyList()
            stringLiterals(expression)
        }
        val at = sourceIndex.pos(entry)
        val id = at.toString()
        val annotatedOwner = entry.getStrictParentOfType<KtAnnotated>() ?: entry
        val target: PsiElement = if (scope == "file") entry.containingFile else annotatedOwner
        suppressions[id] = Suppression(
            id,
            at,
            ids.sorted(),
            scope,
            adjacentComment(entry, annotatedOwner),
            sourceIndex.pos(target),
        )
        suppressionIdByEntry[entry] = id
    }

    fun effectiveSuppressions(element: KtDeclaration): List<String> {
        val ids = TreeSet<String>()
        var p: PsiElement? = element
        while (p != null) {
            if (p is KtAnnotated) {
                for (entry in p.annotationEntries) {
                    suppressionIdByEntry[entry]?.takeIf { it.isNotEmpty() }?.let { ids += it }
                }
            }

            if (p is KtFile) {
                for (entry in p.fileAnnotationList?.annotationEntries.orEmpty()) {
                    suppressionIdByEntry[entry]?.takeIf { it.isNotEmpty() }?.let { ids += it }
                }
            }

            p = p.parent
        }

        return ids.toList()
    }

    private fun directives(file: KtFile): List<Directive> {
        if ("kotachi-ignore" !in file.text) {
            return emptyList()
        }

        val result = ArrayList<Directive>()
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitComment(comment: PsiComment) {
                    val match = DIRECTIVE.find(comment.text) ?: return
                    val scope = if (match.groupValues[1].isEmpty()) "line" else "file"
                    val rules =
                        match.groupValues[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }.sorted()
                    val reason = match.groupValues[3].trim().removeSuffix("*/").trim().takeIf { it.isNotEmpty() }
                    val at = sourceIndex.pos(comment)
                    val (startLine, endLine) = if (scope == "line") directiveLines(comment, at) else 0 to 0
                    result += Directive(at, scope, rules, reason, startLine, endLine)
                }
            },
        )

        return result.sortedBy { it.pos }
    }

    private fun directiveLines(comment: PsiComment, commentPos: Pos): Pair<Int, Int> {
        if (PsiTreeUtil.prevCodeLeaf(comment)?.let { sourceIndex.pos(it).endLine == commentPos.line } == true) {
            return commentPos.line to commentPos.line
        }

        val nextLeaf = PsiTreeUtil.nextCodeLeaf(comment) ?: return 0 to 0
        val firstLine = sourceIndex.pos(nextLeaf).line
        val annotated = PsiTreeUtil.getParentOfType(nextLeaf, KtAnnotatedExpression::class.java, false)
        val baseOffset = annotated?.baseExpression?.textRange?.startOffset ?: 0
        if (annotated != null && nextLeaf.textRange.startOffset < baseOffset) {
            val baseLine = annotated.baseExpression?.let { sourceIndex.pos(it).line } ?: firstLine
            return firstLine to maxOf(firstLine, baseLine)
        }

        val decl = PsiTreeUtil.getParentOfType(nextLeaf, KtDeclaration::class.java, false)
        if (decl != null) {
            val anchor = declarationHeaderAnchor(decl)
            if (nextLeaf.textRange.startOffset <= anchor.textRange.startOffset) {
                return firstLine to maxOf(firstLine, sourceIndex.pos(anchor).endLine)
            }
        }

        return firstLine to firstLine
    }

    private fun isGenerated(path: String, file: KtFile, unit: UnitModel): Boolean {
        if (unit.generatedRoots.any { root -> root.trimEnd('/').let { it.isNotEmpty() && path.startsWith("$it/") } }) {
            return true
        }

        val head = file.text.lineSequence().take(15).joinToString("\n")
        return GENERATED_MARKER.containsMatchIn(head)
    }

    /** Lines with at least one token that is not whitespace or a comment. */
    private fun codeLines(file: KtFile): Int {
        val starts = sourceIndex.lineStartsOf(file)
        var lineIdx = 0
        var lastLine = -1
        var count = 0

        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    // A KDoc is a comment with parts of its own (text, tags), none of them code.
                    if (element is PsiComment) {
                        return
                    }

                    if (element.firstChild == null && element !is PsiWhiteSpace && element.textLength > 0) {
                        val offset = element.textRange.startOffset
                        if (offset < starts[lineIdx]) {
                            lineIdx = 0
                        }

                        while (lineIdx + 1 < starts.size && starts[lineIdx + 1] <= offset) {
                            lineIdx++
                        }

                        if (lineIdx != lastLine) {
                            count++
                            lastLine = lineIdx
                        }
                    }

                    super.visitElement(element)
                }
            },
        )

        return count
    }
}

private fun declarationHeaderAnchor(declaration: KtDeclaration): PsiElement =
    (declaration as? PsiNameIdentifierOwner)?.nameIdentifier
        ?: (declaration as? KtObjectDeclaration)?.getObjectKeyword()
        ?: (declaration as? KtClass)?.getClassOrInterfaceKeyword()
        ?: (declaration as? KtSecondaryConstructor)?.getConstructorKeyword()
        ?: declaration

private fun stringLiterals(expression: KtExpression): List<String> = when (expression) {
    is KtStringTemplateExpression -> if (expression.hasInterpolation()) {
        emptyList()
    } else {
        listOf(expression.entries.joinToString("") { it.text })
    }

    is KtCallExpression ->
        expression.valueArguments
            .mapNotNull { it.getArgumentExpression() }
            .flatMap { stringLiterals(it) }

    is KtCollectionLiteralExpression -> expression.getInnerExpressions().flatMap { stringLiterals(it) }

    else -> emptyList()
}

/** A comment right before the annotation (or what it annotates) or after it on the same line. */
private fun adjacentComment(entry: KtAnnotationEntry, annotatedOwner: PsiElement): String? {
    val holder: PsiElement = entry.parent?.takeIf { it is KtFileAnnotationList } ?: entry
    val owner = (annotatedOwner as? KtAnnotated)?.takeIf { it.annotationEntries.firstOrNull() == entry }

    return commentBefore(entry) ?: commentAfter(entry) ?: commentBefore(holder)
        ?: owner?.let { leadingComment(it) ?: commentBefore(it) }
}

/** The comment ending on the line above [element], with no blank line between. */
private fun commentBefore(element: PsiElement): String? =
    leadingComments(element).lastOrNull()?.let { cleanComment(it.text) }

/** The comment after [element] on the same line. */
private fun commentAfter(element: PsiElement): String? = trailingComment(element)?.let { cleanComment(it.text) }

/** The PSI puts a comment written above a declaration or a statement inside it, before its annotations. */
private fun leadingComment(element: PsiElement): String? {
    var child = element.firstChild
    var comment: PsiComment? = null
    while (child is PsiComment || child is PsiWhiteSpace) {
        if (child is PsiComment && child !is KDoc) {
            comment = child
        } else if (child.text.count { it == '\n' } > 1) {
            comment = null
        }

        child = child.nextSibling
    }

    return comment?.let { cleanComment(it.text) }
}

private val DIRECTIVE =
    Regex("""kotachi-ignore(-file)?\[([A-Za-z0-9,\- ]*)\]\s*:?(.*)""", RegexOption.DOT_MATCHES_ALL)

private val GENERATED_MARKER = Regex("""@generated|[Aa]uto-?generated|DO NOT EDIT|[Gg]enerated by""")
