package demo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File

fun main() = runBlocking {
    // runBlocking bridges from blocking code; its body is not a coroutine thread to protect.
    val text = File("input.txt").readText()
    val service = Service(CoroutineScope(Dispatchers.Default), File("."))
    println(text + service.poll() + service.loadConfig() + service.loadOffloaded())
    service.pause()
    service.start()
    service.startOnIo()
    println(service.all(listOf("a")))
    println(service.lines())
    println(service.blockingOnPurpose())
}
