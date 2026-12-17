package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.SingleImplAbstraction
import io.pfaulabs.kotachi.rules.UnwiredCode
import io.pfaulabs.kotachi.rules.WriteOnlyState
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end verification of `ExternalResourceScanner`, `GraphqlSchemaScanner`, and
 * `BytecodeRefScanner` in mixed Kotlin+Java projects.
 */
class ExternalScannersTest {
    @Test
    fun `ExternalResourceScanner and GraphqlSchemaScanner keep SPI, Spring imports, plugin yml, and GraphQL live`(
        @TempDir root: Path,
    ) {
        writeFile(root, "src/main/resources/META-INF/services/demo.Spi", "demo.SpiImpl\n")
        writeFile(
            root,
            "src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports",
            "demo.MyAutoConfig\n",
        )
        writeFile(root, "src/main/resources/plugin.yml", "name: Demo\nmain: demo.PaperEntry\n")
        writeFile(
            root,
            "src/main/resources/graphql/schema.graphqls",
            "type User { displayName: String! }\n",
        )
        writeFile(
            root,
            "src/main/kotlin/demo/Resources.kt",
            """
            package demo

            interface Spi { fun run() }
            class SpiImpl : Spi { override fun run() = println("spi") }
            class MyAutoConfig
            class PaperEntry

            class User(private val raw: String) {
                val displayName: String get() = raw
                val unusedSecret: String = "dead"
            }

            fun main() { println(User("Ada")) }
            """.trimIndent(),
        )

        val program = extractTestProgram(root, TestProjectSpec(resourceRoots = listOf("src/main/resources")))
        val dead = UnwiredCode.check(program).map { it.message }
        assertFalse(dead.any { "SpiImpl" in it || "`Spi`" in it }, dead.toString())
        assertFalse(dead.any { "MyAutoConfig" in it }, dead.toString())
        assertFalse(dead.any { "PaperEntry" in it }, dead.toString())
        assertFalse(dead.any { "displayName" in it }, dead.toString())
        assertTrue(dead.any { "unusedSecret" in it }, dead.toString())
    }

    @Test
    fun `BytecodeRefScanner resolves exact Java calls, getters, and interface implementors`(@TempDir root: Path) {
        writeFile(
            root,
            "src/main/kotlin/demo/Mixed.kt",
            """
            package demo

            interface Port { fun send(): Int }
            class KotlinPort : Port { override fun send(): Int = 1 }

            class UsedService {
                var count: Int = 0
                var writeOnly: Int = 0

                fun process(): Int {
                    count = 1
                    writeOnly = 2
                    return 3
                }
            }

            class UnusedService { fun process(): Int = 99 }

            fun main() { println(KotlinPort().send()) }
            """.trimIndent(),
        )
        writeFile(
            root,
            "src/main/kotlin/com/example/demo/ReflectiveEngine.kt",
            """
            package com.example.demo

            class ReflectiveEngine
            """.trimIndent(),
        )
        compileSiblingJavaCaller(root)

        val spec = TestProjectSpec(
            javaRoots = listOf("src/main/java"),
            otherClassesDirs = listOf("build/classes/java/main"),
        )
        val program = extractTestProgram(root, spec)
        assertTrue(program.scannedOtherBytecode)

        val unwired = UnwiredCode.check(program).map { it.message }
        assertFalse(unwired.any { "UsedService" in it }, unwired.toString())
        assertFalse(unwired.any { "ReflectiveEngine" in it }, unwired.toString())
        assertTrue(unwired.any { "UnusedService" in it }, unwired.toString())

        // Port has 1 Kotlin impl + 1 compiled Java impl -> SingleImplAbstraction stays silent.
        assertTrue(SingleImplAbstraction.check(program).isEmpty())

        // UsedService.count is read via getCount() in bytecode; writeOnly only has setWriteOnly() called.
        val writeOnly = WriteOnlyState.check(program).map { it.message }
        assertFalse(writeOnly.any { "count" in it }, writeOnly.toString())
        assertTrue(writeOnly.any { "writeOnly" in it }, writeOnly.toString())
    }

    private fun compileSiblingJavaCaller(root: Path) {
        val stubSrc = root.resolve("java-stubs")
        writeFile(stubSrc, "demo/Port.java", "package demo; public interface Port { int send(); }")
        writeFile(
            stubSrc,
            "demo/UsedService.java",
            """
            package demo;
            public class UsedService {
                public int getCount() { return 0; }
                public void setWriteOnly(int v) {}
                public int process() { return 0; }
            }
            """.trimIndent(),
        )
        val javaSrc = root.resolve("src/main/java")
        writeFile(
            javaSrc,
            "demo/JavaCaller.java",
            """
            package demo;
            public class JavaCaller implements Port {
                public static final String ENGINE = "com.example.demo.ReflectiveEngine";
                @Override
                public int send() {
                    UsedService svc = new UsedService();
                    svc.setWriteOnly(5);
                    return svc.process() + svc.getCount();
                }
            }
            """.trimIndent(),
        )
        val stubOut = root.resolve("build/stubs")
        val javaClasses = root.resolve("build/classes/java/main")
        compileJavaSources(listOf(stubSrc.resolve("demo/Port.java"), stubSrc.resolve("demo/UsedService.java")), stubOut)
        compileJavaSources(listOf(javaSrc.resolve("demo/JavaCaller.java")), javaClasses, classpath = stubOut)
    }
}
