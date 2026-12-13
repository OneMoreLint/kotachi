package demo.core

// kotachi-ignore[unwired-code]
fun retired(): String = "a directive without a reason silences nothing"

@Suppress("kotachi:unwired-code")
fun retiredAnnotated(): String = "an annotation without a reason silences nothing"
