package demo.orders

import demo.billing.taxRate

// orders -> billing
class Order(val amount: Int) {
    fun withTax(): Double = amount * (1 + taxRate)
}
