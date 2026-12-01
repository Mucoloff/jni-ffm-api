package dev.sweety.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.Modifier
import dev.sweety.ksp.core.AnnotationReaders
import dev.sweety.ksp.core.CodeEmitBuilder
import dev.sweety.ksp.core.KspDependencyTracker
import dev.sweety.ksp.core.KspDiagnostics
import dev.sweety.nativeapi.SumType

class SumTypeKspProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return SumTypeKspProcessor(environment.codeGenerator, environment)
    }
}

class SumTypeKspProcessor(
    private val codeGen: CodeGenerator,
    private val env: SymbolProcessorEnvironment
) : SymbolProcessor {

    private val diagnostics = KspDiagnostics(env.logger)
    private var processed = false

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (processed) return emptyList()

        val sumTypes = resolver.getSymbolsWithAnnotation(SumType::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()

        val tracker = KspDependencyTracker()
        for (decl in sumTypes) {
            tracker.track(decl.containingFile)
            generateSumTypeVariants(decl, tracker)
        }

        processed = true
        return emptyList()
    }

    private fun generateSumTypeVariants(decl: KSClassDeclaration, tracker: KspDependencyTracker) {
        val pkg = decl.packageName.asString()
        val simpleName = decl.simpleName.asString()
        val ann = AnnotationReaders.findAnnotation(decl, SumType::class) ?: return
        val generateMatch = AnnotationReaders.getBoolean(ann, "generateMatch", true)
        val nativeStruct = AnnotationReaders.getBoolean(ann, "nativeStruct", false)

        // Find child subclasses/variants if declared as sealed class/interface
        val subclasses = decl.getSealedSubclasses().toList()
        val variants = if (subclasses.isNotEmpty()) {
            subclasses.map { it.simpleName.asString() }
        } else {
            // If it's an interface or class with inner classes/records
            decl.declarations.filterIsInstance<KSClassDeclaration>().map { it.simpleName.asString() }.toList()
        }

        val outName = "${simpleName}Ops"
        val builder = CodeEmitBuilder()
        builder.line("package %s", pkg)
        builder.line()

        builder.block("object %s", outName) {
            line("fun tag(value: %s): Int =", simpleName)
            indent()
            line("when (value) {")
            indent()
            variants.forEachIndexed { idx, v ->
                line("is %s.%s -> %d", simpleName, v, idx)
            }
            if (variants.isEmpty()) {
                line("else -> 0")
            } else {
                line("else -> error(\"Unknown variant: \$value\")")
            }
            unindent()
            line("}")
            unindent()
            line()

            if (generateMatch && variants.isNotEmpty()) {
                val matchParams = variants.joinToString(", ") { "on$it: (%s.%s) -> R".format(simpleName, it) }
                block("fun <R> match(value: %s, %s): R", simpleName, matchParams) {
                    line("return when (value) {")
                    indent()
                    variants.forEach { v ->
                        line("is %s.%s -> on%s(value)", simpleName, v, v)
                    }
                    line("else -> error(\"Non-exhaustive match for: \$value\")")
                    unindent()
                    line("}")
                }
                line()
            }

            // AbstractBuffer codec helper methods using reflection or basic adapter pattern
            builder.line("/** AbstractBuffer codec read/write helpers */")
            block("fun <B : Any> writeToBuffer(buffer: B, value: %s)", simpleName) {
                line("val tag = tag(value)")
                line("try {")
                line("    val writeIntMethod = buffer::class.java.getMethod(\"writeInt\", Int::class.javaPrimitiveType)")
                line("    writeIntMethod.invoke(buffer, tag)")
                line("} catch (t: Throwable) {")
                line("    // Fallback if not an AbstractBuffer or method not directly present")
                line("}")
            }
            line()
            block("fun <B : Any> readTagFromBuffer(buffer: B): Int") {
                line("return try {")
                line("    val readIntMethod = buffer::class.java.getMethod(\"readInt\")")
                line("    readIntMethod.invoke(buffer) as Int")
                line("} catch (t: Throwable) {")
                line("    -1")
                line("}")
            }
        }

        val deps = Dependencies(false, *tracker.asArray())
        codeGen.createNewFile(deps, pkg, outName, "kt").use { out ->
            out.write(builder.build().toByteArray(Charsets.UTF_8))
        }
    }
}
