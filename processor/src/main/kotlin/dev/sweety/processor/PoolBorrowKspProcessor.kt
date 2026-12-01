package dev.sweety.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import dev.sweety.ksp.core.AnnotationReaders
import dev.sweety.ksp.core.CodeEmitBuilder
import dev.sweety.ksp.core.KspDependencyTracker
import dev.sweety.ksp.core.KspDiagnostics
import dev.sweety.nativeapi.pool.Acquire
import dev.sweety.nativeapi.pool.Borrows
import dev.sweety.nativeapi.pool.Pooled
import dev.sweety.nativeapi.pool.Release

class PoolBorrowKspProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return PoolBorrowKspProcessor(environment.codeGenerator, environment)
    }
}

class PoolBorrowKspProcessor(
    private val codeGen: CodeGenerator,
    private val env: SymbolProcessorEnvironment
) : SymbolProcessor {

    private val diagnostics = KspDiagnostics(env.logger)
    private var processed = false

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (processed) return emptyList()

        val pooledClasses = resolver.getSymbolsWithAnnotation(Pooled::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()

        val tracker = KspDependencyTracker()
        for (decl in pooledClasses) {
            tracker.track(decl.containingFile)
            generatePoolHandleWrapper(decl, tracker)
        }

        // Diagnostics verification for @Acquire and @Release
        val acquireFunctions = resolver.getSymbolsWithAnnotation(Acquire::class.qualifiedName!!)
            .filterIsInstance<KSFunctionDeclaration>()

        for (fn in acquireFunctions) {
            val parent = fn.parentDeclaration as? KSClassDeclaration
            if (parent != null) {
                val releaseAnn = AnnotationReaders.findAnnotation(fn, Acquire::class)
                val releaseMethodName = AnnotationReaders.getString(releaseAnn!!, "releaseMethod", "release")
                val hasMatchingRelease = parent.getAllFunctions().any { it.simpleName.asString() == releaseMethodName }
                if (!hasMatchingRelease) {
                    val hasReleaseAnn = parent.getAllFunctions().any { AnnotationReaders.hasAnnotation(it, Release::class) }
                    if (!hasReleaseAnn) {
                        diagnostics.warn(
                            "@Acquire-annotated method '${fn.simpleName.asString()}' in '${parent.simpleName.asString()}' lacks matching release method '$releaseMethodName' or @Release",
                            fn
                        )
                    }
                }
            }
        }

        processed = true
        return emptyList()
    }

    private fun generatePoolHandleWrapper(decl: KSClassDeclaration, tracker: KspDependencyTracker) {
        val pkg = decl.packageName.asString()
        val simpleName = decl.simpleName.asString()
        val wrapperName = "${simpleName}PoolHandle"

        val builder = CodeEmitBuilder()
        builder.line("package %s;", pkg)
        builder.line()
        builder.line("import java.util.concurrent.atomic.AtomicBoolean;")
        builder.line("import java.util.function.Consumer;")
        builder.line()
        builder.line("/**")
        builder.line(" * Generated AutoCloseable pool handle wrapper for {@link %s}.", simpleName)
        builder.line(" */")
        builder.block("public final class %s implements AutoCloseable", wrapperName) {
            line("private final %s value;", simpleName)
            line("private final Consumer<%s> releaser;", simpleName)
            line("private final AtomicBoolean closed = new AtomicBoolean(false);")
            line()
            block("public %s(%s value, Consumer<%s> releaser)", wrapperName, simpleName, simpleName) {
                line("if (value == null) throw new IllegalArgumentException(\"Value cannot be null\");")
                line("if (releaser == null) throw new IllegalArgumentException(\"Releaser cannot be null\");")
                line("this.value = value;")
                line("this.releaser = releaser;")
            }
            line()
            block("public %s get()", simpleName) {
                line("checkNotClosed();")
                line("return value;")
            }
            line()
            block("public boolean isClosed()") {
                line("return closed.get();")
            }
            line()
            block("private void checkNotClosed()") {
                line("if (closed.get()) {")
                line("    throw new IllegalStateException(\"Pool handle has already been released\");")
                line("}")
            }
            line()
            line("@Override")
            block("public void close()") {
                line("if (closed.compareAndSet(false, true)) {")
                line("    releaser.accept(value);")
                line("}")
            }
        }

        val deps = Dependencies(false, *tracker.asArray())
        codeGen.createNewFile(deps, pkg, wrapperName, "java").use { out ->
            out.write(builder.build().toByteArray(Charsets.UTF_8))
        }
    }
}
