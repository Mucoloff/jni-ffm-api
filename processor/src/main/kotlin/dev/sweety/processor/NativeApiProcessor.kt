package dev.sweety.processor

import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getAnnotationsByType
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSTypeReference
import dev.sweety.nativeapi.Cabi
import dev.sweety.nativeapi.Core
import dev.sweety.nativeapi.Engine
import dev.sweety.nativeapi.Jni
import dev.sweety.nativeapi.Marshal
import dev.sweety.nativeapi.NativeApi
import dev.sweety.nativeapi.Ptr
import dev.sweety.nativeapi.Strategy
import dev.sweety.nativegen.spi.MarshalStrategy
import dev.sweety.nativegen.spi.NativeShape
import dev.sweety.nativegen.spi.NativeMethod as Method
import dev.sweety.nativegen.spi.NativeType as Kind
import java.util.ServiceLoader
import java.nio.file.Files
import java.nio.file.Path
import java.lang.reflect.Proxy

/**
 * KSP port of the native-API code generator. From one `@NativeApi` interface (declared at the
 * MemorySegment level) it generates, visibly to the Kotlin compiler:
 *
 *  * `RawNatives` + per-backend holder classes, the `native-api.json` descriptor;
 *  * `JniBindings` / `FfmBindings` (+ the shared `Bindings` interface);
 *  * the generic `HashEngineBase<B>` and, when `@Engine` names them, the full concrete
 *    `JniHashEngine` / `FfmHashEngine` and the `EngineFactory` (the last is why this is KSP and
 *    not a javac processor — it must be visible to Kotlin's `HashEngine.of`).
 *
 * Descriptor path comes from the KSP option `native.descriptor`.
 */
class NativeApiProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        NativeApiProcessor(environment.codeGenerator, environment.logger, environment.options)
}

internal fun createCabi(value: String, critical: Boolean, fallible: Boolean = false): Cabi {
    return Proxy.newProxyInstance(
        Cabi::class.java.classLoader,
        arrayOf(Cabi::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "value" -> value
            "critical" -> critical
            "fallible" -> fallible
            "annotationType" -> Cabi::class.java
            else -> null
        }
    } as Cabi
}

internal fun createJni(thunk: String, critical: Boolean): Jni {
    return Proxy.newProxyInstance(
        Jni::class.java.classLoader,
        arrayOf(Jni::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "thunk" -> thunk
            "critical" -> critical
            "annotationType" -> Jni::class.java
            else -> null
        }
    } as Jni
}

internal data class NativeApiSpec(
    val ifaceName: String,
    val pkg: String,
    val coreType: String,
    val names: List<String>,
    val enums: List<String>,
    val methods: List<Method>,
    val holders: List<String>,
    val coreModule: String,
)

@OptIn(KspExperimental::class)
class NativeApiProcessor(
    private val codeGen: CodeGenerator,
    private val logger: KSPLogger,
    private val options: Map<String, String>,
) : SymbolProcessor {

    private var done = false
    private var rustExtras: List<String> = emptyList()

    private val collectedSpecs = mutableListOf<NativeApiSpec>()

    /** Custom engine-layer strategies contributed by plugins on the KSP classpath. */
    private val strategies: List<MarshalStrategy> =
        ServiceLoader.load(MarshalStrategy::class.java, javaClass.classLoader).toList()

    private fun strategyFor(id: String): MarshalStrategy =
        strategies.firstOrNull { it.handles(id) } ?: error("no MarshalStrategy registered for id '$id'")

    /** Custom native thunk shapes contributed by plugins on the KSP classpath. */
    private val nativeShapes: List<NativeShape> =
        ServiceLoader.load(NativeShape::class.java, javaClass.classLoader).toList()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (done) return emptyList()
        rustExtras = processStructsAndTables(resolver, codeGen, logger)
        val symbols = resolver.getSymbolsWithAnnotation(NativeApi::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()
            .toList()
        if (symbols.isEmpty() && rustExtras.isEmpty()) return emptyList()
        done = true
        for (iface in symbols) handle(iface)
        return emptyList()
    }

    override fun finish() {
        if (collectedSpecs.isEmpty() && rustExtras.isEmpty()) return
        writeAggregatedDescriptor(collectedSpecs)
        options["native.cpp.out"]?.let { writeAggregatedCppNative(it, collectedSpecs) }
        options["native.rust.out"]?.let { writeAggregatedRustNative(it, collectedSpecs, rustExtras) }
    }

    private data class EngineData(
        val iface: String,
        val session: String,
        val baseSuffix: String,
        val poolSize: Int,
        val jniImpl: String,
        val ffmImpl: String,
    )

    private fun handle(iface: KSClassDeclaration) {
        val pkg = iface.packageName.asString()
        val api = iface.getAnnotationsByType(NativeApi::class).first()
        val configuredBackends = options["native.backends"]
            ?.split(",")
            ?.map { it.trim().uppercase() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
        val enums = api.backendEnums.toList().let { all ->
            if (configuredBackends.isNullOrEmpty()) all else all.filter { it.uppercase() in configuredBackends }
        }
        val coreType = api.coreType
        val names = enums.map { it.substring(0, 1).uppercase() + it.substring(1).lowercase() }

        val methods = iface.getDeclaredFunctions().mapNotNull { parse(it) }.toList()
        val jni = methods.filter { it.jni != null }
        val ffm = methods.filter { it.cabi != null }
        // Segment-level surface both bindings share: every method present on both backends.
        val both = methods.filter { it.jni != null && it.cabi != null }
        val holders = names.map { "${pkg.replace('.', '/')}/${it}Natives" }

        val engine = iface.getAnnotationsByType(Engine::class).firstOrNull()?.let {
            EngineData(it.iface, it.session, it.baseSuffix, it.poolSize, it.jniImpl, it.ffmImpl)
        }

        val ksFile = iface.containingFile
        if (jni.isNotEmpty()) {
            writeRawNatives(ksFile, pkg, jni)
            names.forEachIndexed { i, n -> writeHolder(ksFile, pkg, "${n}Natives", enums[i], jni) }
            writeJniBindings(ksFile, pkg, names, enums, jni)
        }
        writeBindings(ksFile, pkg, names, enums, both, hasJni = jni.isNotEmpty())
        writeFfmBindings(ksFile, pkg, names, enums, ffm)

        val coreModule = "crate::${coreType.lowercase()}::"
        collectedSpecs.add(NativeApiSpec(iface.simpleName.asString(), pkg, coreType, names, enums, methods, holders, coreModule))

        if (engine != null) {
            val common = methods.filter {
                it.strategy != null && it.cabi != null
            }
            writeEngineBase(ksFile, pkg, engine, common)
            if (engine.jniImpl.isNotEmpty()) writeEngineImpl(ksFile, pkg, engine, methods, jni = true)
            if (engine.ffmImpl.isNotEmpty()) writeEngineImpl(ksFile, pkg, engine, methods, jni = false)
            if (engine.jniImpl.isNotEmpty() && engine.ffmImpl.isNotEmpty()) writeEngineFactory(ksFile, engine)
        }
    }

    // --- generation (text-block templates with %placeholder% substitution) -------

    private fun writeRawNatives(ksFile: KSFile?, pkg: String, jni: List<Method>) = write(
        ksFile, pkg, "RawNatives", "java", RAW_NATIVES
            .replace("%pkg%", pkg)
            .replace("%methods%", join(jni) { "    ${it.loweredReturn()} ${it.name}(${it.loweredParams()});" })
    )

    private fun writeHolder(ksFile: KSFile?, pkg: String, cls: String, backendEnum: String, jni: List<Method>) = write(
        ksFile, pkg, cls, "java", HOLDER
            .replace("%pkg%", pkg)
            .replace("%cls%", cls)
            .replace("%enum%", backendEnum)
            .replace("%methods%", join(jni) {
                "    @Override public native ${it.loweredReturn()} ${it.name}(${it.loweredParams()});"
            })
    )

    private fun writeJniBindings(
        ksFile: KSFile?,
        pkg: String,
        names: List<String>,
        enums: List<String>,
        jni: List<Method>
    ) {
        val cases = names.indices.joinToString("\n") {
            "            case ${enums[it]} -> ${names[it]}Natives.get();"
        }
        val defaultBranch = if (enums.contains("CPP") && enums.contains("RUST")) "" else "\n            default -> throw new UnsupportedOperationException(\"Unsupported backend for JNI: \" + backend);"
        write(
            ksFile, pkg, "JniBindings", "java", JNI_BINDINGS
                .replace("%pkg%", pkg)
                .replace("%cases%", cases + defaultBranch)
                .replace("%wrappers%", join(jni) {
                    "    public ${it.segmentReturn()} ${it.name}(${it.segmentParams()}) {\n" +
                            "        ${jniBody(it)}\n" +
                            "    }"
                })
        )
    }

    private fun writeFfmBindings(ksFile: KSFile?, pkg: String, names: List<String>, enums: List<String>, ffm: List<Method>) {
        val singletons = enums.indices.joinToString("\n\n") {
            "    private static final class Holder_${enums[it]} {\n" +
                "        private static final FfmBindings INSTANCE = new FfmBindings(Backend.${enums[it]});\n" +
                "    }"
        }
        val cases = enums.indices.joinToString("\n") {
            "            case ${enums[it]} -> Holder_${enums[it]}.INSTANCE;"
        }
        val handleClasses = enums.joinToString("\n\n") { enumName ->
            val fields = join(ffm) {
                "        private static final MethodHandle mh_${it.name} = down(LIB, \"${it.cabi!!.value}\", ${it.functionDescriptor()}, ${it.cabi!!.critical});"
            }
            "    private static final class Handles_$enumName {\n" +
                "        private static final SymbolLookup LIB = SymbolLookup.libraryLookup(NativeLib.libraryPath(Backend.$enumName), Arena.global());\n" +
                "$fields\n" +
                "    }"
        }
        val defaultBranch = if (enums.contains("CPP") && enums.contains("RUST")) "" else "\n            default -> throw new UnsupportedOperationException(\"Unsupported backend for FFM: \" + backend);"
        write(
            ksFile, pkg, "FfmBindings", "java", FFM_BINDINGS
                .replace("%pkg%", pkg)
                .replace("%singletons%", singletons)
                .replace("%cases%", cases + defaultBranch)
                .replace("%fields%", handleClasses)
                .replace("%inits%", "        this.backend = backend;")
                .replace("%wrappers%", join(ffm) { m ->
                    val switchCases = enums.joinToString("\n") { enumName ->
                        "                case $enumName -> { ${ffmCall(m, "Handles_$enumName.")} }"
                    }
                    val defaultCase = "\n                default -> throw new UnsupportedOperationException(\"Unsupported backend for FFM: \" + backend);"
                    "    public ${m.segmentReturn()} ${m.name}(${m.segmentParams()}) {\n" +
                            "        try {\n" +
                            "            switch (backend) {\n" +
                            switchCases + defaultCase + "\n" +
                            "            }\n" +
                            "        } catch (Throwable t) {\n" +
                            "            throw wrap(t);\n" +
                            "        }\n" +
                            "    }"
                })
        )
    }

    private fun writeAggregatedDescriptor(specs: List<NativeApiSpec>) {
        val path = options["native.descriptor"]
        if (path == null) {
            logger.warn("native.descriptor option not set; skipping JSON descriptor")
            return
        }
        val allBackends = mutableListOf<String>()
        val allMethods = mutableListOf<String>()
        val allCabi = mutableListOf<String>()
        var primaryCoreType = "Fnv"

        fun target(m: Method): String = m.cabi?.value ?: m.target
            ?: error("no C-ABI target for thunk ${m.name} (set @Strategy(target=...))")
        fun shape(m: Method) = m.customId ?: "plain"
        fun kinds(m: Method) = m.params.joinToString(", ") { "\"${it.kindName()}\"" }

        for (spec in specs) {
            if (spec.coreType.isNotEmpty()) {
                primaryCoreType = spec.coreType
            }
            spec.names.indices.forEach { i ->
                allBackends.add("    {\"name\": \"${spec.names[i]}\", \"holder\": \"${spec.holders[i]}\"}")
            }
            val jni = spec.methods.filter { it.jni != null }
            for (it in jni) {
                allMethods.add("    {\"name\": \"${it.name}\", \"sig\": \"${it.jniSig()}\", \"thunk\": \"${it.jni!!.thunk}\"" +
                        ", \"critical\": ${it.jni!!.critical}, \"shape\": \"${shape(it)}\"" +
                        ", \"ret\": \"${it.ret.kindName()}\", \"params\": [${kinds(it)}], \"target\": \"${target(it)}\"}")
            }
            for (it in spec.methods.filter { it.cabi != null }) {
                val op = if (it.core != null) "\"${it.core!!.name}\"" else "null"
                allCabi.add("    {\"symbol\": \"${it.cabi!!.value}\", \"op\": $op" +
                        ", \"ret\": \"${it.ret.kindName()}\", \"params\": [${kinds(it)}]}" )
            }
        }

        val json = DESCRIPTOR
            .replace("%coreType%", primaryCoreType)
            .replace("%backends%", allBackends.joinToString(",\n"))
            .replace("%methods%", allMethods.joinToString(",\n"))
            .replace("%cabi%", allCabi.joinToString(",\n"))
        val out = Path.of(path)
        out.parent?.let { Files.createDirectories(it) }
        Files.writeString(out, json)
        logger.warn("wrote native descriptor: $out")
    }

    /** C-ABI symbol a JNI thunk routes to: its own @Cabi, or the @Strategy(target). */
    private fun targetOf(m: Method): String =
        m.cabi?.value ?: m.target ?: error("no C-ABI target for thunk ${m.name} (set @Strategy(target=...))")

    private fun writeAggregatedCppNative(path: String, specs: List<NativeApiSpec>) {
        val code = emitCppNative(specs, nativeShapes, ::targetOf)
        if (code.isEmpty()) return
        val out = Path.of(path)
        out.parent?.let { Files.createDirectories(it) }
        Files.writeString(out, code)
        logger.warn("wrote C++ native: $out")
    }

    private fun writeAggregatedRustNative(path: String, specs: List<NativeApiSpec>, extras: List<String>) {
        val code = emitRustNative(specs, extras, nativeShapes, ::targetOf)
        if (code.isEmpty()) return
        val out = Path.of(path)
        out.parent?.let { Files.createDirectories(it) }
        Files.writeString(out, code)
        logger.warn("wrote Rust native: $out")
    }

    private fun writeBindings(
        ksFile: KSFile?,
        pkg: String,
        names: List<String>,
        enums: List<String>,
        common: List<Method>,
        hasJni: Boolean,
    ) {
        val body = if (hasJni) {
            val jniCases = enums.indices.joinToString("\n") {
                "            case ${enums[it]} -> JniBindings.of(backend);"
            }
            val ffmCases = enums.indices.joinToString("\n") {
                "            case ${enums[it]} -> FfmBindings.of(backend);"
            }
            val dualCases = enums.indices.joinToString("\n") {
                "            case ${enums[it]} -> {\n" +
                        "                try {\n" +
                        "                    yield FfmBindings.of(backend);\n" +
                        "                } catch (Throwable ignored) {\n" +
                        "                    yield JniBindings.of(backend);\n" +
                        "                }\n" +
                        "            }"
            }
            BINDINGS_IFACE
                .replace("%pkg%", pkg)
                .replace("%jniCases%", jniCases)
                .replace("%ffmCases%", ffmCases)
                .replace("%dualCases%", dualCases)
                .replace("%methods%", join(common) { "    ${it.segmentReturn()} ${it.name}(${it.segmentParams()});" })
        } else {
            """
            package $pkg;

            import dev.sweety.Backend;
            import dev.sweety.Binding;

            // Generated by NativeApiProcessor. Do not edit. FFM-only surface (no @Jni methods declared).
            public interface Bindings {
                static Bindings of(Binding binding, Backend backend) {
                    return switch (binding) {
                        case JNI -> throw new UnsupportedOperationException("No @Jni methods declared");
                        case FFM, DUAL -> FfmBindings.of(backend);
                    };
                }
            }
            """.trimIndent() + "\n"
        }
        write(ksFile, pkg, "Bindings", "java", body)
    }

    private fun writeEngineBase(ksFile: KSFile?, pkg: String, engine: EngineData, common: List<Method>) {
        val roles = common.filter { it.strategy != Marshal.Op.DIRECT }.associateBy { it.strategy }
        val direct = common.filter { it.strategy == Marshal.Op.DIRECT }
        val create = roles[Marshal.Op.SESSION_CREATE]
        val free = roles[Marshal.Op.SESSION_FREE]
        val reset = roles[Marshal.Op.SESSION_RESET]
        if (create == null || free == null || reset == null) {
            logger.error("@Engine requires SESSION_CREATE/FREE/RESET methods")
            return
        }

        val directMethods = join(direct) {
            "    @Override public ${it.segmentReturn()} ${it.name}(${it.engineParams()}) {\n" +
                    "        ${if (it.ret == Kind.VOID) "" else "return "}bindings.${it.name}(${it.segmentArgs()});\n" +
                    "    }"
        }
        val sessionMethods = listOf(
            Marshal.Op.SESSION_UPDATE,
            Marshal.Op.SESSION_DIGEST,
            Marshal.Op.SESSION_RESET
        ).mapNotNull { roles[it] }.joinToString("\n") {
            "        @Override public ${it.segmentReturn()} ${it.name}(${it.sessionEngineParams()}) {\n" +
                    "            ${if (it.ret == Kind.VOID) "" else "return "}bindings.${it.name}(${it.sessionArgs()});\n" +
                    "        }"
        }

        write(
            ksFile, pkg, engine.baseSuffix, "java", ENGINE_BASE
                .replace("%pkg%", pkg)
                .replace("%iface%", engine.iface)
                .replace("%session%", engine.session)
                .replace("%ifaceName%", simpleName(engine.iface))
                .replace("%sessionName%", simpleName(engine.session))
                .replace("%base%", engine.baseSuffix)
                .replace("%create%", create.name)
                .replace("%reset%", reset.name)
                .replace("%freeMethod%", free.name)
                .replace("%poolSize%", engine.poolSize.toString())
                .replace("%direct%", directMethods)
                .replace("%sessionMethods%", sessionMethods)
        )
    }

    private fun writeEngineImpl(ksFile: KSFile?, pkg: String, engine: EngineData, methods: List<Method>, jni: Boolean) {
        val implFqn = if (jni) engine.jniImpl else engine.ffmImpl
        val bindings = if (jni) "JniBindings" else "FfmBindings"
        val binding = if (jni) "jni" else "ffm"

        // Engine methods that need custom marshalling are emitted by plugin strategies
        // (looked up by their @Strategy id) — the core knows no concrete shape.
        val body = methods.filter { it.customId != null }
            .mapNotNull { strategyFor(it.customId!!).emit(it, binding, methods) }
            .joinToString("\n\n")

        val factoryExpr = if (jni) "$pkg.JniBindings.of(backend)" else "$pkg.FfmBindings.of(backend)"

        write(
            ksFile, packageOf(implFqn), simpleName(implFqn), "java", (if (jni) JNI_ENGINE else FFM_ENGINE)
                .replace("%pkg%", packageOf(implFqn))
                .replace("%cls%", simpleName(implFqn))
                .replace("%baseFqn%", "$pkg.${engine.baseSuffix}")
                .replace("%bindingsFqn%", "$pkg.$bindings")
                .replace("%factoryExpr%", factoryExpr)
                .replace("%methods%", body)
        )
    }

    private fun writeEngineFactory(ksFile: KSFile?, engine: EngineData) {
        val pkg = packageOf(engine.iface)
        write(
            ksFile, pkg, "EngineFactory", "java", ENGINE_FACTORY
                .replace("%pkg%", pkg)
                .replace("%iface%", simpleName(engine.iface))
                .replace("%jniFqn%", engine.jniImpl)
                .replace("%ffmFqn%", engine.ffmImpl)
        )
    }

    private fun jniBody(m: Method): String {
        val call = "h.${m.name}(${m.loweredArgs()})"
        return when (m.ret) {
            Kind.VOID -> "$call;"
            Kind.PTR -> "return MemorySegment.ofAddress($call);"
            else -> "return $call;"
        }
    }

    private fun ffmCall(m: Method, prefix: String = ""): String {
        val invoke = "${prefix}mh_${m.name}.invokeExact(${m.segmentArgs()})"
        return when (m.ret) {
            Kind.VOID -> "$invoke;"
            Kind.PTR -> "return (MemorySegment) $invoke;"
            Kind.LONG -> "return (long) $invoke;"
            Kind.INT -> "return (int) $invoke;"
            Kind.SHORT -> "return (short) $invoke;"
            Kind.BYTE -> "return (byte) $invoke;"
            Kind.DOUBLE -> "return (double) $invoke;"
            Kind.FLOAT -> "return (float) $invoke;"
            else -> error("unsupported FFM return for ${m.name}")
        }
    }

    private fun write(ksFile: KSFile?, pkg: String, name: String, ext: String, body: String) {
        val deps = if (ksFile != null) Dependencies(false, ksFile) else Dependencies(false)
        codeGen.createNewFile(deps, pkg, name, ext).use { it.write(body.toByteArray()) }
    }

    // --- parsing / validation ----------------------------------------------------

    private fun parse(fn: KSFunctionDeclaration): Method? {
        val jniAnn = fn.getAnnotationsByType(Jni::class).firstOrNull()
        val cabiAnn = fn.getAnnotationsByType(Cabi::class).firstOrNull()
        if (jniAnn == null && cabiAnn == null) {
            logger.error("method needs @Jni and/or @Cabi", fn)
            return null
        }
        val jni = jniAnn?.let { createJni(it.thunk, it.critical) }
        val cabi = cabiAnn?.let { createCabi(it.value, it.critical, it.fallible) }

        val retPtr = fn.getAnnotationsByType(Ptr::class).any()
        val ret = classify(fn, fn.returnType, retPtr)
        val params = fn.parameters.map { classify(it, it.type, it.getAnnotationsByType(Ptr::class).any()) }

        val marshal = fn.getAnnotationsByType(Marshal::class).firstOrNull()
        val custom = fn.getAnnotationsByType(Strategy::class).firstOrNull()
        val name = fn.simpleName.asString()
        val engineName = custom?.engine?.ifEmpty { name } ?: name
        val ifaceMethod = custom?.iface ?: true
        val target = custom?.target?.ifEmpty { null }

        if (cabi != null) {
            if (params.any { it.isArray }) logger.error(
                "@Cabi method cannot take arrays (FFM is pointer-based): $name",
                fn
            )
            if (ret.isArray) logger.error("@Cabi method cannot return an array: $name", fn)
        }
        val core = fn.getAnnotationsByType(Core::class).firstOrNull()?.value
        return Method(name, ret, params, jni, cabi, marshal?.value, custom?.id, engineName, ifaceMethod, target, core)
    }

    private fun classify(where: KSAnnotated, type: KSTypeReference?, ptr: Boolean): Kind {
        val qn = type?.resolve()?.declaration?.qualifiedName?.asString()
        if (ptr) {
            if (qn != SEGMENT) logger.error("@Ptr only applies to MemorySegment", where)
            return Kind.PTR
        }
        return when (qn) {
            "kotlin.Unit" -> Kind.VOID
            "kotlin.Long", "java.lang.Long" -> Kind.LONG
            "kotlin.Int", "java.lang.Integer" -> Kind.INT
            "kotlin.Short", "java.lang.Short" -> Kind.SHORT
            "kotlin.Byte", "java.lang.Byte" -> Kind.BYTE
            "kotlin.Double", "java.lang.Double" -> Kind.DOUBLE
            "kotlin.Float", "java.lang.Float" -> Kind.FLOAT
            "kotlin.ByteArray" -> Kind.BYTE_ARRAY
            "kotlin.LongArray" -> Kind.LONG_ARRAY
            SEGMENT -> {
                logger.error("MemorySegment parameter/return must be annotated @Ptr", where); Kind.PTR
            }

            else -> {
                logger.error("unsupported type: $qn", where); Kind.LONG
            }
        }
    }

    private fun join(ms: List<Method>, sep: String = "\n", f: (Method) -> String) =
        ms.joinToString(sep, transform = f)

    private fun simpleName(fqn: String) = fqn.substringAfterLast('.')
    private fun packageOf(fqn: String) = if ('.' in fqn) fqn.substringBeforeLast('.') else ""

    companion object {
        private const val SEGMENT = "java.lang.foreign.MemorySegment"

        private val RAW_NATIVES = """
            package %pkg%;

            // Generated by NativeApiProcessor. Do not edit.
            interface RawNatives {
            %methods%
            }
            """.trimIndent() + "\n"

        private val HOLDER = """
            package %pkg%;

            import dev.sweety.Backend;
            import dev.sweety.NativeLib;

            // Generated by NativeApiProcessor. Do not edit.
            final class %cls% implements RawNatives {
                static { NativeLib.loadForJni(Backend.%enum%); }
                private static final %cls% INSTANCE = new %cls%();

                public static %cls% get() {
                    return INSTANCE;
                }

                private %cls%() {}

            %methods%
            }
            """.trimIndent() + "\n"

        private val JNI_BINDINGS = """
            package %pkg%;

            import dev.sweety.Backend;
            import java.lang.foreign.MemorySegment;

            // Generated by NativeApiProcessor. Do not edit. MemorySegment<->address glue over a JNI holder.
            public final class JniBindings implements Bindings {
                private final RawNatives h;
                private JniBindings(RawNatives h) { this.h = h; }

                public static JniBindings of(Backend backend) {
                    return new JniBindings(switch (backend) {
            %cases%
                    });
                }

            %wrappers%
            }
            """.trimIndent() + "\n"

        private val FFM_BINDINGS = """
            package %pkg%;

            import dev.sweety.Backend;
            import dev.sweety.NativeLib;
            import java.lang.foreign.Arena;
            import java.lang.foreign.FunctionDescriptor;
            import java.lang.foreign.Linker;
            import java.lang.foreign.MemorySegment;
            import java.lang.foreign.SymbolLookup;
            import java.lang.invoke.MethodHandle;
            import static java.lang.foreign.ValueLayout.*;

            // Generated by NativeApiProcessor. Do not edit. Cached FFM downcall handles.
            public final class FfmBindings implements Bindings {
                private static final Linker LINKER = Linker.nativeLinker();

            %singletons%

                public static FfmBindings of(Backend backend) {
                    return switch (backend) {
            %cases%
                    };
                }

                private final Backend backend;

            %fields%

                private FfmBindings(Backend backend) {
            %inits%
                }

                private static MethodHandle down(SymbolLookup lib, String name, FunctionDescriptor fd, boolean critical) {
                    MemorySegment sym = lib.find(name).orElseThrow(() -> new IllegalStateException("missing symbol " + name));
                    return critical
                            ? LINKER.downcallHandle(sym, fd, Linker.Option.critical(false))
                            : LINKER.downcallHandle(sym, fd);
                }

                private static RuntimeException wrap(Throwable t) {
                    return t instanceof RuntimeException re ? re : new RuntimeException(t);
                }

            %wrappers%
            }
            """.trimIndent() + "\n"

        private val DESCRIPTOR = """
            {
              "coreType": "%coreType%",
              "backends": [
            %backends%
              ],
              "methods": [
            %methods%
              ],
              "cabi": [
            %cabi%
              ]
            }
            """.trimIndent() + "\n"

        private val BINDINGS_IFACE = """
            package %pkg%;

            import dev.sweety.Backend;
            import dev.sweety.Binding;
            import java.lang.foreign.MemorySegment;

            // Generated by NativeApiProcessor. Do not edit. Segment-level surface shared by every binding.
            public interface Bindings {
                static Bindings of(Binding binding, Backend backend) {
                    return switch (binding) {
                        case JNI -> switch (backend) {
            %jniCases%
                            default -> JniBindings.of(backend);
                        };
                        case FFM -> switch (backend) {
            %ffmCases%
                            default -> FfmBindings.of(backend);
                        };
                        case DUAL -> switch (backend) {
            %dualCases%
                            default -> {
                                try {
                                    yield FfmBindings.of(backend);
                                } catch (Throwable ignored) {
                                    yield JniBindings.of(backend);
                                }
                            }
                        };
                    };
                }

            %methods%
            }
            """.trimIndent() + "\n"

        private val ENGINE_BASE = """
            package %pkg%;

            import dev.sweety.Backend;
            import dev.sweety.Binding;
            import %iface%;
            import %session%;
            import dev.sweety.mem.NativeObjectPool;
            import org.jetbrains.annotations.NotNull;
            import java.lang.foreign.MemorySegment;

            // Generated by NativeApiProcessor. Do not edit. DIRECT + SESSION half of the %ifaceName% impl,
            // shared across bindings via the generic Bindings parameter B.
            public abstract class %base%<B extends Bindings> implements %ifaceName% {
                protected final Backend backend;
                protected final B bindings;
                private final Binding binding;
                protected final NativeObjectPool<Session> sessions;

                protected %base%(B bindings, Backend backend, Binding binding) {
                    this.bindings = bindings;
                    this.backend = backend;
                    this.binding = binding;
                    this.sessions = NativeObjectPool.threadLocal(() -> new Session(bindings.%create%()))
                            .reset(Session::%reset%)
                            .onDiscard(Session::free)
                            .maxSize(%poolSize%)
                            .build();
                }

            %direct%

                @Override public @NotNull %sessionName% open() {
                    return sessions.acquire();
                }
                
                @Override public @NotNull Backend backend() {
                    return backend;
                }
                
                @Override public @NotNull Binding binding() {
                    return binding;
                }

                final class Session implements %sessionName% {
                    final MemorySegment state;
                    Session(MemorySegment state) { this.state = state; }
            %sessionMethods%
                    @Override public void close() { sessions.release(this); }
                    
                    public void free() {
                        bindings.%freeMethod%(state);
                    }
                }
            }
            """.trimIndent() + "\n"

        private val JNI_ENGINE = """
            package %pkg%;

            import dev.sweety.Backend;
            import dev.sweety.Binding;
            import org.jetbrains.annotations.NotNull;
            import java.lang.foreign.MemorySegment;

            // Generated by NativeApiProcessor. Do not edit. Concrete JNI engine impl; custom
            // methods are emitted by plugin strategies (use fully-qualified names in bodies).
            public final class %cls% extends %baseFqn%<%bindingsFqn%> {
                public %cls%(Backend backend) {
                    super(%factoryExpr%, backend, Binding.JNI);
                }

            %methods%
            }
            """.trimIndent() + "\n"

        private val FFM_ENGINE = """
            package %pkg%;

            import dev.sweety.Backend;
            import dev.sweety.Binding;
            import org.jetbrains.annotations.NotNull;
            import java.lang.foreign.MemorySegment;

            // Generated by NativeApiProcessor. Do not edit. Concrete FFM engine impl; custom
            // methods are emitted by plugin strategies (use fully-qualified names in bodies).
            public final class %cls% extends %baseFqn%<%bindingsFqn%> {
                public %cls%(Backend backend) {
                    super(%factoryExpr%, backend, Binding.FFM);
                }

            %methods%
            }
            """.trimIndent() + "\n"

        private val ENGINE_FACTORY = """
            package %pkg%;

            // Generated by NativeApiProcessor. Do not edit. Bridges Binding to the generated engine impls.
            public final class EngineFactory {
                private EngineFactory() {}

                public static %iface% of(Binding binding, Backend backend) {
                    return switch (binding) {
                        case JNI -> new %jniFqn%(backend);
                        case FFM -> new %ffmFqn%(backend);
                        case DUAL -> {
                            try {
                                yield new %ffmFqn%(backend);
                            } catch (Throwable ignored) {
                                yield new %jniFqn%(backend);
                            }
                        }
                    };
                }
            }
            """.trimIndent() + "\n"
    }
}
