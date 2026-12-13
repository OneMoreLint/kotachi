package demo

// Reported: one implementation, no test double.
interface UserRepository {
    fun find(id: Int): String
}

class UserRepositoryImpl : UserRepository {
    override fun find(id: Int): String = "user$id"
}

// Not reported: two implementations.
interface Clock {
    fun now(): Long
}

class SystemClock : Clock {
    override fun now(): Long = System.currentTimeMillis()
}

object FixedClock : Clock {
    override fun now(): Long = 0L
}

// Not reported: the tests implement it with a fake.
interface Mailer {
    fun send(to: String)
}

class SmtpMailer : Mailer {
    override fun send(to: String) = println("mail to $to")
}

// Reported: an abstract class with one subclass.
abstract class BaseHandler {
    abstract fun handle(): String
}

class GreetingHandler : BaseHandler() {
    override fun handle(): String = "hi"
}

// Not reported: a fun interface is implemented by lambdas.
fun interface Formatter {
    fun format(text: String): String
}

val upper = Formatter { it.uppercase() }

// Not reported: an object expression is a function with names.
interface Notifier {
    fun notify(message: String): String

    companion object {
        val default: Notifier = object : Notifier {
            override fun notify(message: String): String = "notified: $message"
        }
    }
}
