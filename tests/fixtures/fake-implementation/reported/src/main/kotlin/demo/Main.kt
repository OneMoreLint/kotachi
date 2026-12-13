package demo

import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val api: WeatherApi = if (System.currentTimeMillis() > 0) HttpWeatherApi() else NoopWeatherApi()
    println(api.temperature("Oslo"))
    println(api.units())

    val payments = PaymentService()
    println(payments.charge(100))
    payments.refund("p-1")
    println(payments.history("c-1"))
    println(payments.currency())
    payments.audit()
}
