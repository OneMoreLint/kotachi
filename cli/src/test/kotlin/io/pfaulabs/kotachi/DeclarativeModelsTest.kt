package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.BlockingInAsync
import io.pfaulabs.kotachi.rules.Program
import io.pfaulabs.kotachi.rules.SingleImplAbstraction
import io.pfaulabs.kotachi.rules.UnwiredCode
import io.pfaulabs.kotachi.rules.WriteOnlyState
import io.pfaulabs.kotachi.rules.hasProxyTypeAnnotation
import io.pfaulabs.kotachi.semantic.ExtractionResult
import io.pfaulabs.kotachi.semantic.Extractor
import io.pfaulabs.kotachi.semantic.ProjectModel
import io.pfaulabs.kotachi.semantic.UnitModel
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end verification of `deslop-jvm-core` declarative models: `instantiated_annotations`,
 * Dagger/Guice `di_container`, `proxy_type_annotations`, `member_ref_attributes`, SpEL
 * `expr_ref_attributes`, custom-annotation `= legit if:` hints, and `UnitCache` invalidation.
 */
class DeclarativeModelsTest {
    @Test
    fun `instantiated_annotations roots type and overrides but checks unused public helpers`(@TempDir root: Path) {
        writeStubAnnotations(root, SPRING_SERVICE_STUB, KOIN_SINGLE_STUB)
        writeFile(
            root,
            "src/main/kotlin/demo/Services.kt",
            """
            package demo
            import org.koin.core.annotation.Single
            import org.springframework.stereotype.Service

            interface Strategy { fun run(): Int }

            @Service
            class BillingService : Strategy {
                private var auditCount = 0
                override fun run(): Int { auditCount += 1; return 1 }
                fun deadPublicHelper(): Int = 42
            }

            @Single
            class KoinWorker { fun unusedWorkerHelper(): String = "dead" }

            fun main() { println(emptyList<Strategy>().sumOf { it.run() }) }
            """.trimIndent(),
        )

        val program = extractTestProgram(root)
        val unwired = UnwiredCode.check(program).map { it.message }
        assertTrue(unwired.any { "BillingService.deadPublicHelper" in it }, unwired.toString())
        assertTrue(unwired.any { "KoinWorker.unusedWorkerHelper" in it }, unwired.toString())
        assertFalse(unwired.any { "class `BillingService`" in it }, unwired.toString())
        assertFalse(unwired.any { "class `KoinWorker`" in it }, unwired.toString())

        val writeOnly = WriteOnlyState.check(program).map { it.message }
        assertTrue(writeOnly.any { "BillingService.auditCount" in it }, writeOnly.toString())
    }

    @Test
    fun `dagger or guice di_container stops Singleton from rooting unused classes`(@TempDir root: Path) {
        writeStubAnnotations(root, JAKARTA_SINGLETON_STUB)
        writeFile(
            root,
            "src/main/kotlin/demo/App.kt",
            """
            package demo
            import jakarta.inject.Singleton

            @Singleton
            class OrphanBean { fun ping(): Int = 1 }

            fun main() = println("ok")
            """.trimIndent(),
        )

        val withoutDagger = extractTestProgram(root)
        assertFalse(UnwiredCode.check(withoutDagger).any { "class `OrphanBean`" in it.message })

        val withDagger = extractTestProgram(
            root,
            TestProjectSpec(externalArtifacts = listOf("com.google.dagger:dagger:2.51")),
        )
        assertTrue(UnwiredCode.check(withDagger).any { "OrphanBean" in it.message })
    }

    @Test
    fun `proxy_type_annotations respects inheritance, meta-annotations, and protects SingleImplAbstraction`(
        @TempDir root: Path,
    ) {
        writeStubAnnotations(root, SPRING_TX_STUB)
        writeFile(
            root,
            "src/main/kotlin/demo/Proxied.kt",
            """
            package demo
            import org.springframework.transaction.annotation.Transactional

            @Transactional
            annotation class ReadOnlyTx

            interface OrderPort { fun save(): Int }

            @ReadOnlyTx
            class OrderPortImpl : OrderPort { override fun save(): Int = 1 }

            @Transactional
            open class TxBase

            class InheritedTx : TxBase() { fun work(): Int = 2 }

            fun main() {
                val port: OrderPort = OrderPortImpl()
                println(port.save() + InheritedTx().work())
            }
            """.trimIndent(),
        )

        val programAll = extractTestProgram(root)
        assertTrue(programAll.hasProxyTypeAnnotation(programAll.decls.values.first { it.name == "OrderPortImpl" }))
        assertTrue(programAll.hasProxyTypeAnnotation(programAll.decls.values.first { it.name == "work" }))
        assertTrue(SingleImplAbstraction.check(programAll).isEmpty())

        val programOff = extractTestProgram(root, TestProjectSpec(config = Config(metaAnnotations = "off")))
        assertFalse(programOff.hasProxyTypeAnnotation(programOff.decls.values.first { it.name == "OrderPortImpl" }))
        assertTrue(programOff.hasProxyTypeAnnotation(programOff.decls.values.first { it.name == "work" }))
    }

    @Test
    fun `member_ref_attributes and SpEL expr_ref_attributes keep reflective targets live`(@TempDir root: Path) {
        writeStubAnnotations(
            root,
            CIRCUIT_BREAKER_STUB,
            SPRING_BEAN_STUB,
            SPRING_SERVICE_STUB,
            SPRING_PREAUTH_STUB,
            SPRING_CACHEABLE_STUB,
        )
        writeFile(root, "src/main/kotlin/demo/Reflective.kt", REFLECTIVE_SOURCE)

        val dead = UnwiredCode.check(extractTestProgram(root)).map { it.message }
        assertTrue(dead.any { "unusedPoolFn" in it }, dead.toString())
        assertTrue(dead.any { "deadGuardFn" in it }, dead.toString())
        for (live in listOf("recoverOrder", "isCacheable", "start", "stop", "canEdit", "allowed", "isAdmin")) {
            assertFalse(dead.any { live in it }, "expected $live to be live, got: $dead")
        }
    }

    @Test
    fun `legit-if hints name unknown custom annotations while ignoring telemetry and proxy annotations`(
        @TempDir root: Path,
    ) {
        val extJava = root.resolve("ext-java")
        writeFile(extJava, "com/acme/CustomHook.java", "package com.acme; public @interface CustomHook {}")
        writeFile(extJava, "com/acme/CustomField.java", "package com.acme; public @interface CustomField {}")
        val extClasses = root.resolve("build/ext-classes")
        compileJavaSources(
            listOf(extJava.resolve("com/acme/CustomHook.java"), extJava.resolve("com/acme/CustomField.java")),
            extClasses,
        )

        writeStubAnnotations(root, TIMED_STUB, SPRING_TX_STUB)
        writeFile(
            root,
            "src/main/kotlin/demo/Hints.kt",
            """
            package demo
            import com.acme.CustomField
            import com.acme.CustomHook
            import io.micrometer.core.annotation.Timed
            import org.springframework.transaction.annotation.Transactional

            @CustomHook
            class CustomAnnotated { fun go() = 1 }

            @Timed
            @Transactional
            fun metricOnlyDead() = 2

            class Holder {
                @CustomField
                private var token: String = ""
                fun update(v: String) { token = v }
            }

            fun main() = Holder().update("x")
            """.trimIndent(),
        )

        val program = extractTestProgram(
            root,
            TestProjectSpec(classpath = listOf(extClasses.toAbsolutePath().toString())),
        )
        val unwired = UnwiredCode.check(program)
        val customFinding = unwired.first { "class `CustomAnnotated`" in it.message }
        assertTrue("com.acme.CustomHook" in customFinding.legitIf, customFinding.legitIf)
        assertTrue("[models.roots] entry_annotations" in customFinding.legitIf, customFinding.legitIf)

        val metricFinding = unwired.first { "metricOnlyDead" in it.message }
        assertFalse("Timed" in metricFinding.legitIf, metricFinding.legitIf)
        assertFalse("Transactional" in metricFinding.legitIf, metricFinding.legitIf)

        val writeOnly = WriteOnlyState.check(program).first { "Holder.token" in it.message }
        assertTrue("com.acme.CustomField" in writeOnly.legitIf, writeOnly.legitIf)
        assertTrue("[models.roots] binding_annotations" in writeOnly.legitIf, writeOnly.legitIf)
    }

    @Test
    fun `custom blocking_calls in kotachi toml invalidates UnitCache and flags blocking suspend call`(
        @TempDir root: Path,
    ) {
        val libJava = root.resolve("lib-java")
        writeFile(
            libJava,
            "com/acme/LegacyClient.java",
            "package com.acme; public class LegacyClient { public String fetchBlocking() { return \"ok\"; } }",
        )
        val libClasses = root.resolve("build/lib-classes")
        compileJavaSources(listOf(libJava.resolve("com/acme/LegacyClient.java")), libClasses)

        writeFile(
            root,
            "src/main/kotlin/demo/Caller.kt",
            """
            package demo
            import com.acme.LegacyClient

            suspend fun load(client: LegacyClient): String = client.fetchBlocking()
            """.trimIndent(),
        )
        val cacheDir = root.resolve("cache")
        val spec = TestProjectSpec(
            kotlinRoots = listOf("src/main/kotlin/demo"),
            classpath = listOf(libClasses.toAbsolutePath().toString()),
            cacheDir = cacheDir,
        )
        assertTrue(BlockingInAsync.check(extractTestProgram(root, spec)).isEmpty())

        val customConfig = Config.parse(
            """
            [models.async]
            blocking_calls = ["com.acme.LegacyClient#fetchBlocking"]
            """.trimIndent(),
            "kotachi.toml",
        )
        val findings = BlockingInAsync.check(extractTestProgram(root, spec.copy(config = customConfig)))
        assertEquals(1, findings.size)
        assertTrue("com.acme.LegacyClient.fetchBlocking" in findings.single().message)
    }

    @Test
    fun `instantiated beans do not keep dead project interface overrides alive`(@TempDir root: Path) {
        writeStubAnnotations(root, SPRING_SERVICE_STUB)
        writeFile(
            root,
            "src/main/kotlin/demo/Listeners.kt",
            """
            package demo
            import org.springframework.stereotype.Service

            interface EventListener {
                val order: Int
                fun onEvent(msg: String)
            }

            @Service
            class AuditListener : EventListener {
                override val order: Int = 1
                override fun onEvent(msg: String) = println(msg)
            }

            fun dispatch(listeners: List<EventListener>) = listeners.forEach { it.onEvent("hi") }
            fun main() = dispatch(emptyList())
            """.trimIndent(),
        )

        val program = extractTestProgram(root)
        val dead = UnwiredCode.check(program).map { it.message }
        assertTrue(dead.any { "EventListener.order" in it }, dead.toString())
        assertFalse(dead.any { "onEvent" in it }, dead.toString())
    }

    @Test
    fun `generated adapters come alive with live supertypes without rooting dead ones`(@TempDir root: Path) {
        writeFile(
            root,
            "src/main/kotlin/demo/Repos.kt",
            """
            package demo

            interface LiveRepo {
                fun find(): String
                fun deadQuery(): String
            }

            interface DeadCache {
                fun get(): String
            }

            interface DeadContract { fun send(): Int }
            class DeadContractImpl : DeadContract { override fun send(): Int = 1 }

            fun use(repo: LiveRepo) = println(repo.find())
            fun main() = println(::use)
            """.trimIndent(),
        )
        writeFile(
            root,
            "build/generated/ksp/demo/Generated.kt",
            """
            package demo

            class LiveRepoImpl : LiveRepo {
                override fun find(): String = "ok"
                override fun deadQuery(): String = "unused"
            }

            class DeadCacheImpl : DeadCache {
                override fun get(): String = "dead"
            }
            """.trimIndent(),
        )

        val program = extractTestProgram(
            root,
            TestProjectSpec(
                kotlinRoots = listOf("src/main/kotlin", "build/generated/ksp"),
                generatedRoots = listOf("build/generated/ksp"),
            ),
        )
        val dead = UnwiredCode.check(program).map { it.message }
        assertTrue(dead.any { "DeadCache" in it }, dead.toString())
        assertTrue(dead.any { "LiveRepo.deadQuery" in it }, dead.toString())
        assertFalse(dead.any { "LiveRepo.find" in it }, dead.toString())

        // DeadContract's sole implementation is dead -> SingleImplAbstraction does not duplicate unwired-code.
        val singleImpl = SingleImplAbstraction.check(program).map { it.message }
        assertFalse(singleImpl.any { "DeadContract" in it }, singleImpl.toString())
    }
}

internal data class TestProjectSpec(
    val kotlinRoots: List<String> = listOf("src/main/kotlin"),
    val javaRoots: List<String> = emptyList(),
    val resourceRoots: List<String> = emptyList(),
    val generatedRoots: List<String> = emptyList(),
    val otherClassesDirs: List<String> = emptyList(),
    val classpath: List<String> = emptyList(),
    val externalArtifacts: List<String> = emptyList(),
    val config: Config = Config(),
    val cacheDir: Path? = null,
)

internal fun extractTestProgram(root: Path, spec: TestProjectSpec = TestProjectSpec()): Program {
    val models = Config.resolveModels(root, spec.config)
    val unit = UnitModel(
        id = ":/main",
        projectPath = ":",
        sourceSet = "main",
        isTest = false,
        isLibrary = false,
        kotlinRoots = spec.kotlinRoots,
        javaRoots = spec.javaRoots,
        resourceRoots = spec.resourceRoots,
        generatedRoots = spec.generatedRoots,
        classpath = defaultTestClasspath() + spec.classpath,
        dependencies = emptyList(),
        friends = emptyList(),
        languageVersion = null,
        apiVersion = null,
        jvmTarget = "17",
        optIns = emptyList(),
        compilerPlugins = emptyList(),
        freeCompilerArgs = emptyList(),
        mainClasses = emptyList(),
        externalArtifacts = spec.externalArtifacts,
        otherClassesDirs = spec.otherClassesDirs,
    )
    val model = ProjectModel(root.toAbsolutePath().normalize().toString(), null, listOf(unit))
    val jdkHome = Path.of(System.getProperty("java.home"))
    val result = Extractor(model, jdkHome, cacheDir = spec.cacheDir, semanticModels = models.semanticModels()).extract()
    val ok = when (result) {
        is ExtractionResult.Ok -> result
        is ExtractionResult.Failed -> error("extraction failed: ${result.errors}")
    }
    return Program(ok.facts, models)
}

internal fun defaultTestClasspath(): List<String> =
    listOf(Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toAbsolutePath().toString())

internal fun compileJavaSources(sources: List<Path>, outDir: Path, classpath: Path? = null) {
    outDir.createDirectories()
    val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "JDK compiler required" }
    val args = ArrayList<String>()
    args += listOf("--release", "17", "-d", outDir.toAbsolutePath().toString())
    if (classpath != null) {
        args += listOf("-cp", classpath.toAbsolutePath().toString())
    }

    sources.forEach { args += it.toAbsolutePath().toString() }
    val exit = compiler.run(null, null, null, *args.toTypedArray())
    assertEquals(0, exit, "javac failed compiling $sources")
}

internal fun writeFile(root: Path, rel: String, content: String) {
    val file = root.resolve(rel)
    file.parent.createDirectories()
    file.writeText(content)
}

private fun writeStubAnnotations(root: Path, vararg stubs: Pair<String, String>) {
    for ((rel, content) in stubs) {
        writeFile(root, rel, content)
    }
}

private val SPRING_SERVICE_STUB = "src/main/kotlin/org/springframework/stereotype/Service.kt" to
    """
    package org.springframework.stereotype
    annotation class Service(val value: String = "")
    """.trimIndent()
private val KOIN_SINGLE_STUB = "src/main/kotlin/org/koin/core/annotation/Single.kt" to
    "package org.koin.core.annotation\nannotation class Single"
private val JAKARTA_SINGLETON_STUB = "src/main/kotlin/jakarta/inject/Singleton.kt" to
    "package jakarta.inject\nannotation class Singleton"
private val SPRING_TX_STUB = "src/main/kotlin/org/springframework/transaction/annotation/Transactional.kt" to
    "package org.springframework.transaction.annotation\nannotation class Transactional"
private val CIRCUIT_BREAKER_STUB =
    "src/main/kotlin/io/github/resilience4j/circuitbreaker/annotation/CircuitBreaker.kt" to
        """
        package io.github.resilience4j.circuitbreaker.annotation
        annotation class CircuitBreaker(val name: String = "", val fallbackMethod: String = "")
        """.trimIndent()
private val SPRING_BEAN_STUB = "src/main/kotlin/org/springframework/context/annotation/Bean.kt" to
    """
    package org.springframework.context.annotation
    annotation class Bean(val name: Array<String> = [], val initMethod: String = "", val destroyMethod: String = "")
    """.trimIndent()
private val SPRING_PREAUTH_STUB = "src/main/kotlin/org/springframework/security/access/prepost/PreAuthorize.kt" to
    "package org.springframework.security.access.prepost\nannotation class PreAuthorize(val value: String)"
private val SPRING_CACHEABLE_STUB = "src/main/kotlin/org/springframework/cache/annotation/Cacheable.kt" to
    """
    package org.springframework.cache.annotation
    annotation class Cacheable(val value: Array<String> = [], val condition: String = "")
    """.trimIndent()
private val TIMED_STUB = "src/main/kotlin/io/micrometer/core/annotation/Timed.kt" to
    "package io.micrometer.core.annotation\nannotation class Timed"

private val REFLECTIVE_SOURCE = """
    package demo
    import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
    import org.springframework.cache.annotation.Cacheable
    import org.springframework.context.annotation.Bean
    import org.springframework.security.access.prepost.PreAuthorize
    import org.springframework.stereotype.Service

    class Pool {
        fun start() = println("start")
        fun stop() = println("stop")
        fun unusedPoolFn() = println("dead")
    }

    @Service
    class AuthGuard {
        val active: Boolean = true
        fun canEdit(): Boolean = active
        fun deadGuardFn(): Boolean = false
    }

    @Service("namedGuard")
    class CustomGuard { fun allowed(): Boolean = true }

    class SecurityRules {
        companion object { fun isAdmin(): Boolean = true }
    }

    class AppConfig {
        @Bean(initMethod = "start", destroyMethod = "stop")
        fun pool(): Pool = Pool()

        @CircuitBreaker(name = "orders", fallbackMethod = "recoverOrder")
        @PreAuthorize(
            "@authGuard.canEdit() and @namedGuard.allowed() and " +
                "@authGuard.active and T(demo.SecurityRules).isAdmin()"
        )
        @Cacheable(condition = "#root.target.isCacheable()")
        fun placeOrder(): String = "ok"

        private fun recoverOrder(): String = "fallback"
        private fun isCacheable(): Boolean = true
    }

    fun main() = println(AppConfig().placeOrder())
""".trimIndent()
