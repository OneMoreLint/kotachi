package demo

fun main() {
    val users: UserRepository = UserRepositoryImpl()
    println(users.find(1))

    val clocks: List<Clock> = listOf(SystemClock(), FixedClock)
    println(clocks.map { it.now() })

    val mailer: Mailer = SmtpMailer()
    mailer.send("a@example.com")

    val handler: BaseHandler = GreetingHandler()
    println(handler.handle())

    println(upper.format("x"))
    println(Notifier.default.notify("ready"))
}
