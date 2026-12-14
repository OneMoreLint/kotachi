package demo.core

fun greeting(): String = "hello"

// Reported: public, but neither the app nor any module that depends on `:core` calls it.
fun farewell(): String = "bye"
