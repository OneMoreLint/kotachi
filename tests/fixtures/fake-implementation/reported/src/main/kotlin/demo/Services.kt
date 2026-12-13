package demo

import kotlinx.coroutines.delay

interface WeatherApi {
    fun temperature(city: String): Double?

    // Not reported: a default for implementations to override.
    fun units(): String = "metric" // TODO: make configurable
}

class HttpWeatherApi : WeatherApi {
    // Reported: in a real implementation this would call the weather service.
    override fun temperature(city: String): Double? = null
}

class PaymentService {
    // Reported: logs, waits and returns a constant.
    suspend fun charge(amount: Long): Boolean {
        println("charging $amount")
        delay(100) // simulate the gateway
        return true
    }

    // Reported: an empty body under a TODO.
    fun refund(id: String) {
        // TODO: implement refunds
    }

    // Reported: the trailing comment gives it away.
    fun history(customer: String): List<Payment> = listOf(Payment("p-1", 100), Payment("p-2", 250)) // mock data

    // Not reported: the constant is the answer, and no comment says otherwise.
    fun currency(): String = "EUR"

    // Not reported: the comment says the constant is the behavior.
    fun audit() {
        // no-op: the gateway audits payments
    }
}

data class Payment(val id: String, val amount: Long)

// Not reported: a null object; its methods are constants by design.
class NoopWeatherApi : WeatherApi {
    // Placeholder for when the service is down: answers "unknown".
    override fun temperature(city: String): Double? = null
}
