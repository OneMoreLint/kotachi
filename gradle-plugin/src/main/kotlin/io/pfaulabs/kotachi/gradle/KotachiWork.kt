package io.pfaulabs.kotachi.gradle

import io.pfaulabs.kotachi.api.Engine
import io.pfaulabs.kotachi.api.Fixing
import io.pfaulabs.kotachi.api.Request
import org.gradle.api.provider.Property
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import java.io.File
import java.io.ObjectOutputStream
import java.net.URLClassLoader
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs the analyzer in a Gradle worker process and writes its [io.pfaulabs.kotachi.api.Outcome]
 * to a file for [KotachiTask], since a work action returns nothing. The analyzer brings its own Kotlin
 * compiler and standard library, so its jars get a class loader of their own that shares only the API
 * package with this plugin. A worker process serves later builds too, and keeps the analyzer loaded.
 */
internal abstract class KotachiWork : WorkAction<KotachiWork.Parameters> {
    interface Parameters : WorkParameters {
        /** The kotachi install. */
        val home: Property<String>

        val request: Property<Request>

        /** Set for `kotachiFix`; absent for `kotachiCheck`. */
        val fixing: Property<Fixing>

        /** The file to write the outcome to. */
        val outcome: Property<String>
    }

    override fun execute() {
        val engine = engine(File(parameters.home.get(), "lib/kotachi-classpath.jar"))
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = engine.javaClass.classLoader
        val outcome = try {
            val request = parameters.request.get()
            val fixing = parameters.fixing.orNull
            if (fixing == null) engine.check(request) else engine.fix(request, fixing)
        } finally {
            thread.contextClassLoader = previous
        }

        ObjectOutputStream(File(parameters.outcome.get()).outputStream()).use { it.writeObject(outcome) }
    }

    private companion object {
        val cached = AtomicReference<CachedEngine?>()

        /** The analyzer of the install whose classpath jar is [classpath]; a rebuilt install loads anew. */
        @Synchronized
        fun engine(classpath: File): Engine {
            val key = cacheKey(classpath)
            val current = cached.get()
            if (current != null && current.key == key) {
                return current.engine
            }

            // The jar's manifest lists the install's other jars, in the launcher's order.
            val loader = URLClassLoader(
                "kotachi",
                arrayOf(classpath.toURI().toURL()),
                ApiOnly(Engine::class.java.classLoader),
            )
            var kept = false
            val engine = try {
                val created = loader.loadClass(Engine.IMPLEMENTATION).getConstructor().newInstance() as Engine
                cached.getAndSet(CachedEngine(key, loader, created))?.loader?.close()
                kept = true
                created
            } finally {
                if (!kept) {
                    loader.close()
                }
            }

            return engine
        }

        private fun cacheKey(classpath: File): String {
            val libDir = classpath.parentFile

            @Suppress("ForbiddenMethodCall") // sorted by file name
            val jars = libDir?.listFiles { file -> file.isFile && file.name.endsWith(".jar") }
                ?.sortedBy { it.name }
                .orEmpty()
            val fingerprint = jars.joinToString(";") { "${it.name}:${it.length()}:${it.lastModified()}" }
            return "${classpath.absolutePath}|$fingerprint"
        }
    }
}

private data class CachedEngine(val key: String, val loader: URLClassLoader, val engine: Engine)

/** The parent of the analyzer's class loader: the JDK, and the API package from this plugin. */
private class ApiOnly(private val api: ClassLoader) : ClassLoader("kotachi-api", getPlatformClassLoader()) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name.startsWith(API_PACKAGE)) {
            val loaded = api.loadClass(name)
            if (resolve) {
                resolveClass(loaded)
            }

            return loaded
        }

        return super.loadClass(name, resolve)
    }

    companion object {
        private const val API_PACKAGE = "io.pfaulabs.kotachi.api."

        init {
            registerAsParallelCapable()
        }
    }
}
