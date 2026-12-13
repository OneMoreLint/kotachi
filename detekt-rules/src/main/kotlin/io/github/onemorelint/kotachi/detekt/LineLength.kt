package io.github.onemorelint.kotachi.detekt

import com.intellij.psi.util.PsiTreeUtil
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtStringTemplateExpression

/**
 * No line is longer than [MAX] characters. ktlint and detekt's MaxLineLength both skip a line
 * whose excess is a string literal; this rule does not. Raw strings (`"""`) are exempt: a
 * regex or a fixture reads better unbroken.
 */
class LineLength(config: Config) : Rule(config, "Lines are at most $MAX characters, string literals included.") {
    override fun visit(root: KtFile) {
        super.visit(root)
        var offset = 0
        for (line in root.text.split('\n')) {
            if (line.length > MAX) {
                val element = root.findElementAt(offset + MAX)
                val template = PsiTreeUtil.getParentOfType(element, KtStringTemplateExpression::class.java, false)
                if (element != null && template?.text?.startsWith("\"\"\"") != true) {
                    val message = "This line is ${line.length} characters long; the limit is $MAX."
                    report(Finding(Entity.from(element), message))
                }
            }

            offset += line.length + 1
        }
    }

    companion object {
        /** The same limit as `max_line_length` in `.editorconfig`. */
        const val MAX = 120
    }
}
