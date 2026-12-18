package io.pfaulabs.kotachi.detekt

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Location
import dev.detekt.api.Rule
import dev.detekt.api.SourceLocation
import dev.detekt.api.TextLocation
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import java.nio.file.Path

/**
 * No line is longer than [MAX] characters. ktlint and detekt's MaxLineLength both skip a line
 * whose excess is a string literal; this rule does not. Raw strings (`"""`) are exempt: a
 * regex or a fixture reads better unbroken.
 */
class LineLength(config: Config) : Rule(config, "Lines are at most $MAX characters, string literals included.") {
    override fun visit(root: KtFile) {
        super.visit(root)
        val path = Path.of(root.virtualFilePath)
        var offset = 0
        for ((index, line) in root.text.split('\n').withIndex()) {
            if (line.length > MAX) {
                val element = root.findElementAt(offset + MAX)
                if (element != null && !isRawStringContent(element, offset + line.trimEnd().length)) {
                    val lineNumber = index + 1
                    val location = Location(
                        SourceLocation(lineNumber, 1),
                        SourceLocation(lineNumber, line.length + 1),
                        TextLocation(offset, offset + line.length),
                        path,
                    )
                    val message = "This line is ${line.length} characters long; the limit is $MAX."
                    report(Finding(Entity.from(element, location), message))
                }
            }

            offset += line.length + 1
        }
    }

    private fun isRawStringContent(element: PsiElement, trimmedLineEnd: Int): Boolean {
        val template = when (val parent = element.parent) {
            is KtLiteralStringTemplateEntry -> parent.parent as? KtStringTemplateExpression

            is KtStringTemplateExpression -> parent.takeIf {
                val end = element.textRange.endOffset
                element.text == "\"\"\"" && end == parent.textRange.endOffset && end >= trimmedLineEnd
            }

            else -> null
        } ?: return false
        return template.text.dropWhile { it == '$' }.startsWith("\"\"\"")
    }

    companion object {
        /** The same limit as `max_line_length` in `.editorconfig`. */
        const val MAX = 120
    }
}
