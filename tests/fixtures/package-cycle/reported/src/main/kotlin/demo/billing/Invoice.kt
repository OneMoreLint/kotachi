package demo.billing

import demo.orders.Order

const val taxRate = 0.2

// billing -> orders
class Invoice(private val order: Order) {
    fun total(): Double = order.withTax()
}
