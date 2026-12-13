package demo

import demo.orders.Order
import demo.billing.Invoice

fun main() {
    println(Invoice(Order(1)).total())
}
