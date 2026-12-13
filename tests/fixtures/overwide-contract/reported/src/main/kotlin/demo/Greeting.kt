package demo

// Reported: every call passes a non-null String.
fun greet(name: String?): String = "hello, " + (name ?: "stranger")

// Called with null: the contract is used.
fun shout(text: String?): String = text?.uppercase() ?: ""

// Called with a nullable value.
fun quiet(text: String?): String = text?.lowercase() ?: ""

// One call leaves the parameter to its null default.
fun sign(name: String? = null): String = name ?: "anonymous"

// Passed around as a value: kotachi cannot see what the receiver passes.
fun label(name: String?): String = "[" + (name ?: "") + "]"

// Called from Java.
fun fromJava(name: String?): String = name.orEmpty()

open class Base {
    // Overridable: subclasses and callers outside fix the signature.
    open fun render(value: Int?): String = value?.toString() ?: "-"
}

class Formatter {
    // Reported: a member called with non-null values only.
    fun pad(text: String?, width: Int): String = (text ?: "").padStart(width)
}
