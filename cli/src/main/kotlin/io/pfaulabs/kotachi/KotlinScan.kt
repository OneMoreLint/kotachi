package io.pfaulabs.kotachi

/** Whether a file has no code left (only whitespace, comments, package, imports, and `@file:` annotations). */
internal fun hasNoCode(text: String): Boolean = HeaderScanner(text).isCodeFree()

internal object KotlinScan {
    /** Advances past `//`, `/* ... */`, or string/char literal at [i]; returns [i] if none, or -1 if unclosed. */
    fun skipCommentOrString(text: String, i: Int, limit: Int = text.length): Int = when {
        text.startsWith("//", i) -> {
            val nl = text.indexOf('\n', i + 2)
            if (nl < 0 || nl >= limit) limit else nl + 1
        }

        text.startsWith("/*", i) -> skipBlockComment(text, i, limit)

        text[i] == '"' || text[i] == '\'' -> skipStringLiteral(text, i, limit)

        else -> i
    }

    /** Index after a nested `/* ... */` comment starting at [start], or -1 if unclosed before [limit]. */
    fun skipBlockComment(text: String, start: Int, limit: Int = text.length): Int {
        var i = start + 2
        var depth = 1
        while (i < limit && depth > 0) {
            when {
                i + 1 < limit && text[i] == '/' && text[i + 1] == '*' -> {
                    depth++
                    i += 2
                }

                i + 1 < limit && text[i] == '*' && text[i + 1] == '/' -> {
                    depth--
                    i += 2
                }

                else -> i++
            }
        }

        return if (depth == 0) i else -1
    }

    /** Index after a `"""..."""`, `"..."`, or `'...'` literal starting at [start], or -1 if unclosed. */
    private fun skipStringLiteral(text: String, start: Int, limit: Int): Int {
        val tripleQuote = "\"\"\""
        if (start + tripleQuote.length <= limit && text.startsWith(tripleQuote, start)) {
            val end = text.indexOf(tripleQuote, start + tripleQuote.length)
            if (end < 0 || end + tripleQuote.length > limit) {
                return -1
            }

            var i = end + tripleQuote.length
            while (i < limit && text[i] == '"') {
                i++
            }

            return i
        }

        val quote = text[start]
        var i = start + 1
        while (i < limit) {
            val ch = text[i++]
            if (ch == '\\') {
                if (i >= limit) {
                    return -1
                }

                i++
            } else if (ch == quote) {
                return i
            }
        }

        return -1
    }

    /** Outer `?:` in `[start, end)`, ignoring strings, comments, and parenthesized/braced subexpressions. */
    fun findOuterElvis(text: String, start: Int, end: Int): Int? {
        if (text.startsWith("?:", start)) {
            return start
        }

        var i = start
        var depth = 0
        var found: Int? = null
        while (i < end) {
            val skipped = skipCommentOrString(text, i, end)
            if (skipped < 0) {
                return null
            }

            if (skipped != i) {
                i = skipped
                continue
            }

            when {
                text[i] in "([{" -> {
                    depth++
                    i++
                }

                text[i] in ")]}" -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    i++
                }

                depth == 0 && i + 1 < end && text.startsWith("?:", i) -> {
                    found = i
                    i += 2
                }

                else -> i++
            }
        }

        return found
    }
}

private class HeaderScanner(private val text: String) {
    private var i = 0

    fun isCodeFree(): Boolean {
        while (true) {
            if (!skipTrivia()) {
                return false
            }

            if (i >= text.length) {
                return true
            }

            val consumed = when {
                text[i] == '@' -> skipFileAnnotation()

                else -> when (readIdentifier()) {
                    "package" -> skipQualifiedName(allowWildcard = false)
                    "import" -> skipImport()
                    else -> false
                }
            }
            if (!consumed) {
                return false
            }
        }
    }

    private fun skipTrivia(): Boolean {
        while (i < text.length) {
            when {
                text[i].isWhitespace() -> i++

                text.startsWith("//", i) -> {
                    val nl = text.indexOf('\n', i + 2)
                    i = if (nl < 0) text.length else nl + 1
                }

                text.startsWith("/*", i) -> {
                    val next = KotlinScan.skipBlockComment(text, i)
                    if (next < 0) {
                        return false
                    }

                    i = next
                }

                else -> return true
            }
        }

        return true
    }

    private fun skipImport(): Boolean {
        if (!skipQualifiedName(allowWildcard = true)) {
            return false
        }

        val saved = i
        if (skipTrivia() && readIdentifier() == "as") {
            return skipTrivia() && readIdentifier() != null
        }

        i = saved
        return true
    }

    private fun skipQualifiedName(allowWildcard: Boolean): Boolean {
        if (!skipTrivia() || readIdentifier() == null) {
            return false
        }

        while (true) {
            val saved = i
            if (!skipTrivia() || text.getOrNull(i) != '.') {
                i = saved
                return true
            }

            i++
            if (!skipTrivia()) {
                return false
            }

            if (allowWildcard && text.getOrNull(i) == '*') {
                i++
                return true
            }

            if (readIdentifier() == null) {
                return false
            }
        }
    }

    private fun skipFileAnnotation(): Boolean {
        i++ // '@'
        if (!skipTrivia() || readIdentifier() != "file") {
            return false
        }

        if (!skipTrivia() || text.getOrNull(i) != ':') {
            return false
        }

        i++ // ':'
        if (!skipTrivia()) {
            return false
        }

        if (text.getOrNull(i) == '[') {
            return skipBalanced('[', ']')
        }

        if (!skipQualifiedName(allowWildcard = false)) {
            return false
        }

        val saved = i
        if (skipTrivia() && text.getOrNull(i) == '(') {
            return skipBalanced('(', ')')
        }

        i = saved
        return true
    }

    private fun skipBalanced(open: Char, close: Char): Boolean {
        i++ // open
        var depth = 1
        while (i < text.length && depth > 0) {
            val skipped = KotlinScan.skipCommentOrString(text, i)
            if (skipped < 0) {
                return false
            }

            if (skipped != i) {
                i = skipped
                continue
            }

            when (text[i++]) {
                open -> depth++
                close -> depth--
            }
        }

        return depth == 0
    }

    private fun readIdentifier(): String? {
        val ch = text.getOrNull(i) ?: return null
        if (ch == '`') {
            val end = text.indexOf('`', i + 1)
            if (end < 0) {
                return null
            }

            val word = text.substring(i, end + 1)
            i = end + 1
            return word
        }

        if (!ch.isJavaIdentifierStart()) {
            return null
        }

        val start = i++
        while (i < text.length && text[i].isJavaIdentifierPart()) {
            i++
        }

        return text.substring(start, i)
    }
}
