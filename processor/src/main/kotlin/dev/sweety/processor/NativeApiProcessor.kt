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
import java.lang.annotation.Annotation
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

private fun createCabi(value: String, critical: Boolean): Cabi {
    return Proxy.newProxyInstance(
        Cabi::class.java.classLoader,
        arrayOf(Cabi::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "value" -> value
            "critical" -> critical
            "annotationType" -> Cabi::class.java
            else -> null
        }
    } as Cabi
}

private fun createJni(thunk: String, critical: Boolean): Jni {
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

@OptIn(KspExperimental::class)
class NativeApiProcessor(
    private val codeGen: CodeGenerator,
    private val logger: KSPLogger,
    private val options: Map<String, String>,
) : SymbolProcessor {

    private var done = false
    private var rustExtras: List<String> = emptyList()

    private data class NativeApiSpec(
        val ifaceName: String,
        val pkg: String,
        val coreType: String,
        val names: List<String>,
        val enums: List<String>,
        val methods: List<Method>,
        val holders: List<String>,
        val coreModule: String,
    )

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
        val enums = api.backendEnums.toList()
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
        writeRawNatives(ksFile, pkg, jni)
        names.forEachIndexed { i, n -> writeHolder(ksFile, pkg, "${n}Natives", enums[i], jni) }
        writeBindings(ksFile, pkg, names, enums, both)
        writeJniBindings(ksFile, pkg, names, enums, jni)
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
        val cppSpecs = specs.filter { it.enums.contains("CPP") }
        if (cppSpecs.isEmpty()) return

        fun cParam(k: Kind) = when (k) {
            Kind.PTR -> "void*"
            Kind.LONG -> "int64_t"
            Kind.INT -> "int32_t"
            Kind.SHORT -> "int16_t"
            Kind.BYTE -> "uint8_t"
            Kind.DOUBLE -> "double"
            Kind.FLOAT -> "float"
            else -> error("cParam $k")
        }
        fun cRet(k: Kind) = when (k) {
            Kind.VOID -> "void"
            Kind.PTR -> "void*"
            Kind.LONG -> "uint64_t"
            Kind.INT -> "int32_t"
            Kind.SHORT -> "int16_t"
            Kind.BYTE -> "uint8_t"
            Kind.DOUBLE -> "double"
            Kind.FLOAT -> "float"
            else -> error("cRet $k")
        }
        fun jniType(k: Kind) = when (k) {
            Kind.PTR, Kind.LONG -> "jlong"
            Kind.INT -> "jint"
            Kind.SHORT -> "jshort"
            Kind.BYTE -> "jbyte"
            Kind.DOUBLE -> "jdouble"
            Kind.FLOAT -> "jfloat"
            Kind.BYTE_ARRAY -> "jbyteArray"
            Kind.LONG_ARRAY -> "jlongArray"
            Kind.VOID -> "void"
        }
        fun callArg(k: Kind, v: String) = when (k) {
            Kind.PTR -> "reinterpret_cast<void*>($v)"
            Kind.LONG -> "static_cast<int64_t>($v)"
            Kind.INT -> "static_cast<int32_t>($v)"
            Kind.SHORT -> "static_cast<int16_t>($v)"
            Kind.BYTE -> "static_cast<uint8_t>($v)"
            Kind.DOUBLE -> "static_cast<double>($v)"
            Kind.FLOAT -> "static_cast<float>($v)"
            else -> error("callArg $k")
        }
        fun sig(symbol: String, ret: Kind, params: List<Kind>, named: Boolean) =
            "${cRet(ret)} $symbol(${params.mapIndexed { i, k -> cParam(k) + if (named) " p$i" else "" }.joinToString(", ")})"

        fun plainThunk(m: Method): String {
            val params = m.params.mapIndexed { i, k -> "${jniType(k)} p$i" }
            val args = m.params.mapIndexed { i, k -> callArg(k, "p$i") }.joinToString(", ")
            val head = "${jniType(m.ret)} ${m.jni!!.thunk}(JNIEnv*, jclass${if (params.isEmpty()) "" else ", " + params.joinToString(", ")}) {"
            val call = "${targetOf(m)}($args)"
            val stmt = when (m.ret) {
                Kind.VOID -> "$call;"
                Kind.PTR -> "return reinterpret_cast<jlong>($call);"
                else -> "return static_cast<${jniType(m.ret)}>($call);"
            }
            return "    $head $stmt }"
        }

        fun lifecycle(m: Method, core: String): String {
            val head = "${sig(m.cabi!!.value, m.ret, m.params, true)} {"
            val body = when (m.core!!) {
                dev.sweety.nativeapi.Core.Op.NEW -> "return new $core();"
                dev.sweety.nativeapi.Core.Op.FREE -> "delete static_cast<$core*>(p0);"
                dev.sweety.nativeapi.Core.Op.UPDATE -> "static_cast<$core*>(p0)->update(static_cast<const uint8_t*>(p1), p2);"
                dev.sweety.nativeapi.Core.Op.DIGEST -> "return static_cast<const $core*>(p0)->digest();"
                dev.sweety.nativeapi.Core.Op.RESET -> "static_cast<$core*>(p0)->reset();"
                dev.sweety.nativeapi.Core.Op.HASH -> "return $core::hash(static_cast<const uint8_t*>(p0), p1);"
            }
            return "$head $body }"
        }

        fun thunk(m: Method): String = if (m.customId == null) plainThunk(m)
        else (nativeShapes.firstOrNull { it.handles(m.customId!!, "cpp") }
            ?: error("no NativeShape for id '${m.customId}' (cpp)")).emitThunk(m, "cpp")

        val sb = StringBuilder()
        sb.appendLine("// Generated from @NativeApi by NativeApiProcessor. Do not edit.")
        sb.appendLine("#include <jni.h>")
        sb.appendLine("#include <cstddef>")
        sb.appendLine("#include <cstdint>")

        val coreTypes = cppSpecs.flatMap { spec ->
            spec.methods.filter { it.cabi != null && it.core != null }.map { spec.coreType }
        }.distinct()
        for (ct in coreTypes) {
            sb.appendLine("#include \"${ct.lowercase()}.hpp\"")
        }
        sb.appendLine()

        val allCabi = cppSpecs.flatMap { it.methods.filter { m -> m.cabi != null } }.distinctBy { it.cabi!!.value }
        sb.appendLine("extern \"C\" {")
        allCabi.forEach { sb.appendLine("${sig(it.cabi!!.value, it.ret, it.params, false)};") }
        sb.appendLine("}").appendLine()

        sb.appendLine("extern \"C\" {")
        for (spec in cppSpecs) {
            spec.methods.filter { it.cabi != null && it.core != null }
                .forEach { sb.appendLine(lifecycle(it, spec.coreType)) }
        }
        sb.appendLine("}").appendLine()

        sb.appendLine("namespace {")
        val allJni = cppSpecs.flatMap { it.methods.filter { m -> m.jni != null } }.distinctBy { it.jni!!.thunk }
        allJni.forEach { sb.appendLine(thunk(it)) }
        sb.appendLine()

        for (spec in cppSpecs) {
            val cppIdx = spec.enums.indexOf("CPP")
            val holder = spec.holders[cppIdx]
            val specJni = spec.methods.filter { it.jni != null }
            val tableVar = "kRegistrations_${spec.ifaceName}"
            val holderVar = "kHolder_${spec.ifaceName}"
            sb.appendLine("    const char* $holderVar = \"$holder\";")
            sb.appendLine("    const JNINativeMethod ${tableVar}[] = {")
            specJni.forEach { sb.appendLine("        {const_cast<char*>(\"${it.name}\"), const_cast<char*>(\"${it.jniSig()}\"), reinterpret_cast<void*>(${it.jni!!.thunk})},") }
            sb.appendLine("    };")
        }
        sb.appendLine("} // namespace").appendLine()

        sb.appendLine("extern \"C\" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {")
        sb.appendLine("    JNIEnv* env = nullptr;")
        sb.appendLine("    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_24) != JNI_OK) return -1;")
        for (spec in cppSpecs) {
            val tableVar = "kRegistrations_${spec.ifaceName}"
            val holderVar = "kHolder_${spec.ifaceName}"
            val specJni = spec.methods.filter { it.jni != null }
            if (specJni.isNotEmpty()) {
                sb.appendLine("    {")
                sb.appendLine("        jclass cls = env->FindClass($holderVar);")
                sb.appendLine("        if (!cls) return -1;")
                sb.appendLine("        if (env->RegisterNatives(cls, $tableVar, sizeof($tableVar) / sizeof(${tableVar}[0])) < 0) return -1;")
                sb.appendLine("    }")
            }
        }
        sb.appendLine("    return JNI_VERSION_24;")
        sb.appendLine("}")

        val out = Path.of(path)
        out.parent?.let { Files.createDirectories(it) }
        Files.writeString(out, sb.toString())
        logger.warn("wrote C++ native: $out")
    }

    private fun writeAggregatedRustNative(path: String, specs: List<NativeApiSpec>, extras: List<String>) {
        val rustSpecs = specs.filter { it.enums.contains("RUST") }
        if (rustSpecs.isEmpty() && extras.isEmpty()) return

        fun jniType(k: Kind) = when (k) {
            Kind.PTR, Kind.LONG -> "jlong"
            Kind.INT -> "jint"
            Kind.SHORT -> "jshort"
            Kind.BYTE -> "jbyte"
            Kind.DOUBLE -> "jdouble"
            Kind.FLOAT -> "jfloat"
            else -> error("rust jni type $k")
        }
        fun callArg(k: Kind, v: String) = when (k) {
            Kind.PTR -> "$v as *mut c_void"
            Kind.LONG -> "$v as usize"
            Kind.INT -> "$v as i32"
            Kind.SHORT -> "$v as i16"
            Kind.BYTE -> "$v as u8"
            Kind.DOUBLE -> "$v as f64"
            Kind.FLOAT -> "$v as f32"
            else -> error("rust arg $k")
        }

        fun lifecycle(m: Method, core: String, coreModule: String): String {
            val s = m.cabi!!.value
            return when (m.core!!) {
                dev.sweety.nativeapi.Core.Op.NEW ->
                    "#[no_mangle] pub extern \"C\" fn $s() -> *mut c_void { Box::into_raw(Box::new($core::new())) as *mut c_void }"
                dev.sweety.nativeapi.Core.Op.FREE ->
                    "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void) { if !h.is_null() { drop(Box::from_raw(h as *mut $core)); } }"
                dev.sweety.nativeapi.Core.Op.UPDATE ->
                    "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void, data: *mut c_void, len: usize) { let fnv = &mut *(h as *mut $core); if !data.is_null() && len != 0 { fnv.update(std::slice::from_raw_parts(data as *const u8, len)); } }"
                dev.sweety.nativeapi.Core.Op.DIGEST ->
                    "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void) -> u64 { (*(h as *const $core)).digest() }"
                dev.sweety.nativeapi.Core.Op.RESET ->
                    "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void) { (*(h as *mut $core)).reset(); }"
                dev.sweety.nativeapi.Core.Op.HASH ->
                    "#[no_mangle] pub unsafe extern \"C\" fn $s(data: *mut c_void, len: usize) -> u64 { if data.is_null() || len == 0 { $core::hash(&[]) } else { $core::hash(std::slice::from_raw_parts(data as *const u8, len)) } }"
            }
        }

        fun plainThunk(m: Method): String {
            val sigParams = m.params.mapIndexed { i, k -> ", p$i: ${jniType(k)}" }.joinToString("")
            val args = m.params.mapIndexed { i, k -> callArg(k, "p$i") }.joinToString(", ")
            val (arrow, wl, wr) = when (m.ret) {
                Kind.VOID -> Triple("", "", "")
                else -> Triple(" -> ${jniType(m.ret)}", "", " as ${jniType(m.ret)}")
            }
            return "unsafe extern \"system\" fn ${m.jni!!.thunk}(_e: JNIEnv, _c: JClass$sigParams)$arrow { $wl${targetOf(m)}($args)$wr }"
        }

        fun thunk(m: Method): String = if (m.customId == null) plainThunk(m)
        else (nativeShapes.firstOrNull { it.handles(m.customId!!, "rust") }
            ?: error("no NativeShape for id '${m.customId}' (rust)")).emitThunk(m, "rust")

        val sb = StringBuilder()
        sb.appendLine("// Generated from @NativeApi by NativeApiProcessor. Do not edit.")
        sb.appendLine("use jni::objects::{JByteArray, JClass, JLongArray, ReleaseMode};")
        sb.appendLine("use jni::sys::{jbyte, jshort, jint, jlong, jfloat, jdouble, jlongArray, JNI_VERSION_24};")
        sb.appendLine("use jni::{JNIEnv, JavaVM, NativeMethod};")
        sb.appendLine("use std::os::raw::c_void;")

        for (spec in rustSpecs) {
            if (spec.methods.any { it.cabi != null && it.core != null }) {
                sb.appendLine("use ${spec.coreModule}${spec.coreType};")
            }
        }
        sb.appendLine("use crate::cabi::*;")
        sb.appendLine()

        for (spec in rustSpecs) {
            spec.methods.filter { it.cabi != null && it.core != null }
                .forEach { sb.appendLine(lifecycle(it, spec.coreType, spec.coreModule)) }
        }
        sb.appendLine()

        val allJni = rustSpecs.flatMap { it.methods.filter { m -> m.jni != null } }.distinctBy { it.jni!!.thunk }
        allJni.forEach { sb.appendLine(thunk(it)) }
        sb.appendLine()

        for (spec in rustSpecs) {
            val rustIdx = spec.enums.indexOf("RUST")
            val holder = spec.holders[rustIdx]
            val specJni = spec.methods.filter { it.jni != null }
            val regFn = "registrations_${spec.ifaceName}"
            val holderConst = "HOLDER_CLASS_${spec.ifaceName}"
            sb.appendLine("const $holderConst: &str = \"$holder\";")
            sb.appendLine("fn $regFn() -> [NativeMethod; ${specJni.size}] {")
            sb.appendLine("    [")
            specJni.forEach { sb.appendLine("        NativeMethod { name: \"${it.name}\".into(), sig: \"${it.jniSig()}\".into(), fn_ptr: ${it.jni!!.thunk} as *mut c_void },") }
            sb.appendLine("    ]")
            sb.appendLine("}")
            sb.appendLine()
        }

        sb.appendLine("#[no_mangle]")
        sb.appendLine("pub extern \"system\" fn JNI_OnLoad(vm: JavaVM, _r: *mut c_void) -> jint {")
        sb.appendLine("    let mut env = match vm.get_env() { Ok(e) => e, Err(_) => return -1 };")
        for (spec in rustSpecs) {
            val regFn = "registrations_${spec.ifaceName}"
            val holderConst = "HOLDER_CLASS_${spec.ifaceName}"
            val specJni = spec.methods.filter { it.jni != null }
            if (specJni.isNotEmpty()) {
                sb.appendLine("    {")
                sb.appendLine("        let cls = match env.find_class($holderConst) { Ok(c) => c, Err(_) => return -1 };")
                sb.appendLine("        if env.register_native_methods(&cls, &$regFn()).is_err() { return -1; }")
                sb.appendLine("    }")
            }
        }
        sb.appendLine("    JNI_VERSION_24 as jint")
        sb.appendLine("}")

        if (extras.isNotEmpty()) {
            sb.appendLine()
            extras.forEach { sb.appendLine(it).appendLine() }
        }

        val out = Path.of(path)
        out.parent?.let { Files.createDirectories(it) }
        Files.writeString(out, sb.toString())
        logger.warn("wrote Rust native: $out")
    }

    private fun writeBindings(ksFile: KSFile?, pkg: String, names: List<String>, enums: List<String>, common: List<Method>) {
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
        write(
            ksFile, pkg, "Bindings", "java", BINDINGS_IFACE
                .replace("%pkg%", pkg)
                .replace("%jniCases%", jniCases)
                .replace("%ffmCases%", ffmCases)
                .replace("%dualCases%", dualCases)
                .replace("%methods%", join(common) { "    ${it.segmentReturn()} ${it.name}(${it.segmentParams()});" })
        )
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
        val cabi = cabiAnn?.let { createCabi(it.value, it.critical) }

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
                            ? LINKER.downcallHandle(sym, fd, Linker.Option.critical(true))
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
