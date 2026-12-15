package io.github.onemorelint.kotachi.gradle

import io.github.onemorelint.kotachi.api.Engine
import io.github.onemorelint.kotachi.api.Fixing
import io.github.onemorelint.kotachi.api.Request
import org.gradle.api.provider.Property
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import java.io.File
import java.io.ObjectOutputStream
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs the analyzer in a Gradle worker process and writes its [io.github.onemorelint.kotachi.api.Outcome]
 * to a file for [KotachiTask], since a work action returns nothing. The analyzer brings its own Kotlin
 * compiler and standard library, so its jars get a class loader of their own that shares only the API
 * package with this plugin. A worker process serves later builds too, and keeps the analyzer loaded.
 */
abstract class KotachiWork : WorkAction<KotachiWork.Parameters> {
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
            val fixing = parameters.fixing.orNull
            if (fixing == null) engine.check(parameters.request.get()) else engine.fix(parameters.request.get(), fixing)
        } finally {
            thread.contextClassLoader = previous
        }

        ObjectOutputStream(File(parameters.outcome.get()).outputStream()).use { it.writeObject(outcome) }
    }

    private companion object {
        // determinism: lookup only
        val engines = ConcurrentHashMap<String, Engine>()

        /** The analyzer of the install whose classpath jar is [classpath]; a rebuilt install loads anew. */
        fun engine(classpath: File): Engine = engines.computeIfAbsent("$classpath@${classpath.lastModified()}") {
            // The jar's manifest lists the install's other jars, in the launcher's order.
            val loader = URLClassLoader("kotachi", arrayOf(classpath.toURI().toURL()), ApiOnly)
            loader.loadClass(Engine.IMPLEMENTATION).getConstructor().newInstance() as Engine
        }
    }
}

/** The parent of the analyzer's class loader: the JDK, and the API package from this plugin. */
private object ApiOnly : ClassLoader("kotachi-api", getPlatformClassLoader()) {
    private val api: ClassLoader = Engine::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> = if (name.startsWith(API_PACKAGE)) {
        api.loadClass(name)
    } else {
        super.loadClass(name, resolve)
    }

    private const val API_PACKAGE = "io.github.onemorelint.kotachi.api."
}
