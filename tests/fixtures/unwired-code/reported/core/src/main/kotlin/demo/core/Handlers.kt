package demo.core

interface Handler<T> {
    fun handle(value: T): String
}

class ByteHandler : Handler<Byte> {
    override fun handle(value: Byte): String = "byte $value"

    override fun toString(): String = "ByteHandler"
}

class ShortHandler : Handler<Short> {
    override fun handle(value: Short): String = "short $value"
}

fun over(value: Int): Int = value + 1

fun over(value: String): String = value + "!"
