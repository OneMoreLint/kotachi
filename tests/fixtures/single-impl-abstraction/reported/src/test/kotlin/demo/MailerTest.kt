package demo

import kotlin.test.Test
import kotlin.test.assertEquals

class FakeMailer : Mailer {
    val sent = mutableListOf<String>()

    override fun send(to: String) {
        sent += to
    }
}

class MailerTest {
    @Test
    fun sends() {
        val mailer = FakeMailer()
        mailer.send("b@example.com")
        assertEquals(listOf("b@example.com"), mailer.sent)
    }
}
