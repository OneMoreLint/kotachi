package demo.legacy

/** The report the first version printed. */
class OldReport(private val lines: List<String>) {
    fun text(): String = render(lines)
}

fun render(lines: List<String>): String = lines.joinToString("\n")
