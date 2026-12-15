package foo.starred.ktscript.core.modifier

import foo.starred.ktscript.KTScriptInitializer
import foo.starred.ktscript.api.annotation.dependency.Dependencies
import foo.starred.ktscript.api.annotation.type.Library
import foo.starred.ktscript.core.host.KTScriptHost
import foo.starred.ktscript.core.modifier.PackageModifier.source
import foo.starred.ktscript.core.module.impl.KTScriptModule
import foo.starred.ktscript.api.lifecycle.singleton.impl.KTScriptSingletons
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import kotlin.script.experimental.api.*
import kotlin.script.experimental.jvm.baseClassLoader
import kotlin.script.experimental.jvm.jvm

object LibraryModifier {
    val libraries = ConcurrentHashMap<String, Any>()
    val modules = ConcurrentHashMap<String, KTScriptModule>()
    val compiled = ConcurrentHashMap<String, CompiledScript>()
    var loader = URLClassLoader(emptyArray(), KTScriptHost::class.java.classLoader)

    fun type(name: String): KotlinType? {
        val instance = libraries[name]
        if (instance != null) return KotlinType(instance::class)

        val directory = KTScriptInitializer.DIRECTORY.resolve(name)
        val file = directory.resolve("library.kts").takeIf(File::isFile) ?: return null
        val pack = PackageModifier.modify(file)
        return runCatching { KotlinType(loader.loadClass("$pack.Library").kotlin) }.getOrNull()
    }

    fun sort(files: List<File>): List<File> {
        val names = files.associateBy { PackageModifier.module(it) }
        val seen = HashSet<File>()
        val sorted = mutableListOf<File>()

        fun visit(file: File) {
            if (!seen.add(file)) return
            CompilationModifier.libraries(file.readText()).forEach { name -> names[name]?.let(::visit) }
            sorted.add(file)
        }

        files.forEach(::visit)
        return sorted
    }

    private fun configuration(file: File): ScriptCompilationConfiguration {
        val properties = CompilationModifier.libraries(file.readText()).associateWith {
            KotlinType("${PackageModifier.modify(KTScriptInitializer.DIRECTORY.resolve("$it/library.kts"))}.Library")
        }
        if (properties.isEmpty()) return CompilationModifier.configuration

        return ScriptCompilationConfiguration(CompilationModifier.configuration) { providedProperties(properties) }
    }

    fun load(file: File): Boolean {
        val folder = PackageModifier.module(file)
        val module = modules.computeIfAbsent(folder) { KTScriptModule(folder, file, false) }

        try {
            val source = source(file)
            val config = ScriptEvaluationConfiguration {
                jvm {
                    baseClassLoader(loader)
                }

                implicitReceivers(module)
            }

            val script = compiled[folder] ?: when (val result = KTScriptHost.host.runInCoroutineContext { KTScriptHost.host.compiler(source, CompilationModifier.configuration) }) {
                is ResultWithDiagnostics.Failure -> return KTScriptHost.error("compilation", file, result.reports)
                is ResultWithDiagnostics.Success -> result.value
            }

            val klass = when (val result = KTScriptHost.host.runInCoroutineContext { script.getClass(config) }) {
                is ResultWithDiagnostics.Failure -> return KTScriptHost.error("class load", file, result.reports)
                is ResultWithDiagnostics.Success -> result.value
            }

            val dependencies = klass.java.getAnnotation(Dependencies::class.java)
            if (dependencies != null && !CompilationModifier.validate(file, dependencies.libraries, dependencies.mods, dependencies.minecraft)) return false

            val eval = when (val result = KTScriptHost.host.runInCoroutineContext { KTScriptHost.host.evaluator(script, config) }) {
                is ResultWithDiagnostics.Failure -> return KTScriptHost.error("evaluation", file, result.reports)
                is ResultWithDiagnostics.Success -> result.value
            }

            if (eval.returnValue is ResultValue.Error) {
                val error = (eval.returnValue as ResultValue.Error).error
                val root = generateSequence(error) { it.cause }.last()
                val trace = root.stackTrace.take(8).joinToString("\n   at ")

                KTScriptInitializer.LOGGER.error("Script library error in ${file.name}:\n - ${root.javaClass.name}: ${root.message}\n   at $trace")
                return false
            }

            val instance = (eval.returnValue as? ResultValue.Value)?.scriptInstance ?: (eval.returnValue as? ResultValue.Value)?.value ?: (eval.returnValue as? ResultValue.Unit)?.scriptInstance ?: (eval.returnValue as? ResultValue.Unit)?.let { klass.java.getDeclaredConstructor().newInstance() }
            if (instance != null) {
                val annotation = klass.java.getAnnotation(Library::class.java)
                val identifier = annotation?.id?.takeIf { it.isNotBlank() } ?: folder

                libraries[identifier] = instance
                if (identifier != folder) libraries[folder] = instance
            }

            return true
        } catch (exception: Throwable) {
            KTScriptInitializer.LOGGER.error("Script library error in ${file.name}", exception)
            return false
        }
    }

    fun reload(files: List<File>) {
        val old = loader
        runCatching { old.close() }

        for (module in modules.values) module.unregister()
        modules.clear()
        compiled.clear()
        KTScriptSingletons.evict { it.javaClass.classLoader === old }

        val urls = files.mapNotNull { file -> PackageModifier.key(file).let { (key, time) -> KTScriptHost.cache.resolve("$key-$time.jar").takeIf { it.isFile }?.toURI()?.toURL() } }.toTypedArray()
        loader = URLClassLoader(urls, KTScriptHost::class.java.classLoader)
        libraries.clear()
    }

    fun compile(file: File): Boolean {
        val folder = PackageModifier.module(file)
        val (key, time) = PackageModifier.key(file)
        val jar = KTScriptHost.cache.resolve("$key-$time.jar")
        if (jar.isFile) {
            val script = KTScriptHost.jars.get(source(file), CompilationModifier.configuration)
            if (script != null) {
                compiled[folder] = script
                return true
            }
        }

        compiled[folder] = when (val result = KTScriptHost.host.runInCoroutineContext { KTScriptHost.host.compiler(source(file), CompilationModifier.configuration) }) {
            is ResultWithDiagnostics.Failure -> return KTScriptHost.error("compilation", file, result.reports)
            is ResultWithDiagnostics.Success -> result.value
        }

        if (jar.isFile) {
            CompilationBinaryModifier.promote(jar)
        }

        return true
    }
}
