package io.github.onemorelint.kotachi

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class SelectRulesTest {
    private val path = Path.of(".")

    private fun select(options: Options, config: String = "") =
        selectRules(options, Config.parse(config.lines().filter { it.isNotBlank() }, "kotachi.toml"))

    @Test
    fun `default profile`() {
        assertEquals(listOf("blocking-in-async", "overwide-contract", "unwired-code"), select(Options(path)))
    }

    @Test
    fun `the file selects and ignores`() {
        val onlyAndIgnore = """
            only = ["overwide-contract", "unwired-code"]
            ignore = ["unwired-code"]
        """.trimIndent()
        assertEquals(listOf("overwide-contract"), select(Options(path), onlyAndIgnore))
        assertEquals(
            listOf("blocking-in-async", "unwired-code"),
            select(Options(path), "[rules.overwide-contract]\nenabled = false"),
        )
    }

    @Test
    fun `--only beats the file's ignore`() {
        assertEquals(
            listOf("overwide-contract"),
            select(Options(path, only = listOf("overwide-contract")), "ignore = [\"overwide-contract\"]"),
        )
    }

    @Test
    fun `--profile beats the file's only and rule overrides`() {
        val config = """
            only = ["unwired-code"]
        """.trimIndent()
        assertEquals(
            listOf("long-file", "package-cycle", "wide-directory"),
            select(Options(path, profile = "architecture"), config),
        )
        assertEquals(
            listOf("long-file", "package-cycle", "wide-directory"),
            select(Options(path, profile = "architecture"), "[rules.unwired-code]\nenabled = true"),
        )
    }

    @Test
    fun `--ignore replaces the file's ignore`() {
        assertEquals(
            listOf("overwide-contract", "unwired-code"),
            select(Options(path, ignore = listOf("blocking-in-async")), "ignore = [\"unwired-code\"]"),
        )
    }
}
