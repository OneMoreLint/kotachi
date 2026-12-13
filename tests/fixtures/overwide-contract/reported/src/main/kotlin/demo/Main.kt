package demo

fun main(args: Array<String>) {
    println(greet("world"))
    println(greet(args.first()))
    println(shout(null))
    val maybe: String? = args.firstOrNull()
    println(quiet(maybe))
    println(sign())
    println(sign("me"))
    println(listOf("a", "b").map(::label))
    println(Base().render(1))
    println(Formatter().pad("x", 4))
    println(Caller.call())
}
