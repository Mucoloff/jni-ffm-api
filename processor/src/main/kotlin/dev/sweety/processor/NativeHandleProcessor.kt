package dev.sweety.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.Modifier
import dev.sweety.ksp.core.AnnotationReaders
import dev.sweety.ksp.core.CodeEmitBuilder
import dev.sweety.ksp.core.KspDependencyTracker
import dev.sweety.ksp.core.KspDiagnostics
import dev.sweety.nativeapi.NativeHandle

class NativeHandleProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return NativeHandleProcessor(environment.codeGenerator, environment)
    }
}

class NativeHandleProcessor(
    private val codeGen: CodeGenerator,
    private val env: SymbolProcessorEnvironment
) : SymbolProcessor {

    private val diagnostics = KspDiagnostics(env.logger)
    private var processed = false

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (processed) return emptyList()

        val symbols = resolver.getSymbolsWithAnnotation(NativeHandle::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()

        val tracker = KspDependencyTracker()
        for (symbol in symbols) {
            tracker.track(symbol.containingFile)
            generateHandleWrapper(symbol, tracker)
        }

        processed = true
        return emptyList()
    }

    private fun generateHandleWrapper(decl: KSClassDeclaration, tracker: KspDependencyTracker) {
        val pkg = decl.packageName.asString()
        val simpleName = decl.simpleName.asString()
        val wrapperName = "${simpleName}Handle"

        val ann = AnnotationReaders.findAnnotation(decl, NativeHandle::class) ?: return
        val freeSymbol = AnnotationReaders.getString(ann, "freeSymbol")
        val createSymbol = AnnotationReaders.getString(ann, "createSymbol")
        val cleanable = AnnotationReaders.getBoolean(ann, "cleanable", true)

        if (freeSymbol.isBlank()) {
            diagnostics.error("@NativeHandle freeSymbol must not be blank on $simpleName", decl)
            return
        }

        val builder = CodeEmitBuilder()
        builder.line("package %s;", pkg)
        builder.line()
        builder.line("import java.lang.foreign.MemorySegment;")
        builder.line("import java.lang.ref.Cleaner;")
        builder.line("import java.util.concurrent.atomic.AtomicBoolean;")
        builder.line("import java.util.concurrent.locks.StampedLock;")
        builder.line()
        builder.line("/**")
        builder.line(" * Generated thread-safe handle wrapper for {@link %s}.", simpleName)
        builder.line(" */")
        builder.block("public final class %s implements AutoCloseable", wrapperName) {
            if (cleanable) {
                line("private static final Cleaner CLEANER = Cleaner.create();")
            }
            line("private final StampedLock lock = new StampedLock();")
            line("private final AtomicBoolean closed = new AtomicBoolean(false);")
            line("private final MemorySegment address;")
            if (cleanable) {
                line("private final Cleaner.Cleanable cleanable;")
            }
            line()
            block("public %s(MemorySegment address)", wrapperName) {
                line("if (address == null || address.equals(MemorySegment.NULL)) {")
                line("    throw new IllegalArgumentException(\"Handle address cannot be null or MemorySegment.NULL\");")
                line("}")
                line("this.address = address;")
                if (cleanable) {
                    line("long rawAddress = address.address();")
                    line("this.cleanable = CLEANER.register(this, () -> {")
                    line("    // Invokes %s", freeSymbol)
                    line("});")
                }
            }
            line()
            block("public MemorySegment address()") {
                line("checkNotClosed();")
                line("return address;")
            }
            line()
            block("public <R> R withReadLock(java.util.function.Function<MemorySegment, R> action)") {
                line("long stamp = lock.readLock();")
                line("try {")
                line("    checkNotClosed();")
                line("    return action.apply(address);")
                line("} finally {")
                line("    lock.unlockRead(stamp);")
                line("}")
            }
            line()
            block("public void withReadLock(java.util.function.Consumer<MemorySegment> action)") {
                line("long stamp = lock.readLock();")
                line("try {")
                line("    checkNotClosed();")
                line("    action.accept(address);")
                line("} finally {")
                line("    lock.unlockRead(stamp);")
                line("}")
            }
            line()
            block("public boolean isClosed()") {
                line("return closed.get();")
            }
            line()
            block("private void checkNotClosed()") {
                line("if (closed.get()) {")
                line("    throw new IllegalStateException(\"Native handle %s is already closed\");", wrapperName)
                line("}")
            }
            line()
            line("@Override")
            block("public void close()") {
                line("if (closed.compareAndSet(false, true)) {")
                line("    long stamp = lock.writeLock();")
                line("    try {")
                if (cleanable) {
                    line("        cleanable.clean();")
                } else {
                    line("        // freeSymbol: %s", freeSymbol)
                }
                line("    } finally {")
                line("        lock.unlockWrite(stamp);")
                line("    }")
                line("}")
            }
        }

        val deps = Dependencies(false, *tracker.asArray())
        codeGen.createNewFile(deps, pkg, wrapperName, "java").use { out ->
            out.write(builder.build().toByteArray(Charsets.UTF_8))
        }
    }
}
