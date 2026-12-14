package demo.shared

// Not reported: `:legacy` depends on `:shared` and is left out, so it may call this.
fun format(text: String): String = "[$text]"
