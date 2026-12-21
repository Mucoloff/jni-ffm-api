package dev.sweety.processor

import dev.sweety.nativeapi.Core
import dev.sweety.nativegen.spi.NativeShape
import dev.sweety.nativegen.spi.NativeMethod as Method
import dev.sweety.nativegen.spi.NativeType as Kind

/**
 * Pure C++ native boundary emitter extracted from [NativeApiProcessor].
 * Emits zero-overhead `noexcept` C-ABI forward declarations, optional `@Core`
 * lifecycle bodies, JNI thunks (with opt-in `CabiStatus` + out-pointer for
 * `@Cabi(fallible = true)`), and a leak-free `JNI_OnLoad`.
 */
internal fun emitCppNative(
    specs: List<NativeApiSpec>,
    nativeShapes: List<NativeShape>,
    targetOf: (Method) -> String,
): String {
    val cppSpecs = specs.filter { it.enums.contains("CPP") }
    if (cppSpecs.isEmpty()) return ""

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

    fun sig(symbol: String, ret: Kind, params: List<Kind>, named: Boolean, fallible: Boolean = false): String {
        val paramList = params.mapIndexed { i, k -> cParam(k) + if (named) " p$i" else "" }.toMutableList()
        val returnType = if (fallible) {
            if (ret != Kind.VOID) {
                paramList.add("${cRet(ret)}*" + if (named) " out" else "")
            }
            "int32_t"
        } else {
            cRet(ret)
        }
        return "$returnType $symbol(${paramList.joinToString(", ")}) noexcept"
    }

    fun plainThunk(m: Method): String {
        val params = m.params.mapIndexed { i, k -> "${jniType(k)} p$i" }
        val args = m.params.mapIndexed { i, k -> callArg(k, "p$i") }.joinToString(", ")
        val head = "${jniType(m.ret)} ${m.jni!!.thunk}(JNIEnv*, jclass${if (params.isEmpty()) "" else ", " + params.joinToString(", ")}) noexcept {"
        val fallible = m.cabi?.fallible == true
        val stmt = if (fallible) {
            if (m.ret == Kind.VOID) {
                "int32_t rc = ${targetOf(m)}($args); (void)rc;"
            } else {
                val outArg = if (args.isEmpty()) "&out" else "$args, &out"
                val retExpr = if (m.ret == Kind.PTR) "reinterpret_cast<jlong>(out)" else "static_cast<${jniType(m.ret)}>(out)"
                "${cRet(m.ret)} out{}; int32_t rc = ${targetOf(m)}($outArg); if (rc != 0) return 0; return $retExpr;"
            }
        } else {
            val call = "${targetOf(m)}($args)"
            when (m.ret) {
                Kind.VOID -> "$call;"
                Kind.PTR -> "return reinterpret_cast<jlong>($call);"
                else -> "return static_cast<${jniType(m.ret)}>($call);"
            }
        }
        return "    $head $stmt }"
    }

    fun lifecycle(m: Method, core: String): String {
        val head = "${sig(m.cabi!!.value, m.ret, m.params, true)} {"
        val body = when (m.core!!) {
            Core.Op.NEW -> "return new $core();"
            Core.Op.FREE -> "if (p0) delete static_cast<$core*>(p0);"
            Core.Op.UPDATE -> "static_cast<$core*>(p0)->update(static_cast<const uint8_t*>(p1), p2);"
            Core.Op.DIGEST -> "return static_cast<const $core*>(p0)->digest();"
            Core.Op.RESET -> "static_cast<$core*>(p0)->reset();"
            Core.Op.HASH -> "return $core::hash(static_cast<const uint8_t*>(p0), p1);"
        }
        return "$head $body }"
    }

    fun thunk(m: Method): String = if (m.customId == null) plainThunk(m)
    else (nativeShapes.firstOrNull { it.handles(m.customId!!, "cpp") }
        ?: error("no NativeShape for id '${m.customId}' (cpp)")).emitThunk(m, "cpp")

    val allJni = cppSpecs.flatMap { it.methods.filter { m -> m.jni != null } }.distinctBy { it.jni!!.thunk }
    val lifecycleLines = cppSpecs.flatMap { spec ->
        spec.methods.filter { it.cabi != null && it.core != null }
            .map { lifecycle(it, spec.coreType) }
    }
    if (allJni.isEmpty() && lifecycleLines.isEmpty()) return ""

    val allCabi = cppSpecs.flatMap { it.methods.filter { m -> m.cabi != null } }.distinctBy { it.cabi!!.value }
    val hasFallible = cppSpecs.any { spec -> spec.methods.any { it.cabi?.fallible == true } }

    val sb = StringBuilder()
    sb.appendLine("// Generated from @NativeApi by NativeApiProcessor. Do not edit.")
    if (allJni.isNotEmpty()) sb.appendLine("#include <jni.h>")
    sb.appendLine("#include <cstddef>")
    sb.appendLine("#include <cstdint>")

    val coreTypes = cppSpecs.flatMap { spec ->
        spec.methods.filter { it.cabi != null && it.core != null }.map { spec.coreType }
    }.distinct()
    for (ct in coreTypes) {
        sb.appendLine("#include \"${ct.lowercase()}.hpp\"")
    }
    sb.appendLine()

    if (hasFallible) {
        sb.appendLine("enum class CabiStatus : int32_t {")
        sb.appendLine("    OK = 0,")
        sb.appendLine("    NULL_PTR = -1,")
        sb.appendLine("    AUTH_OR_SIG_FAIL = -2,")
        sb.appendLine("    BUFFER_TOO_SMALL = -3,")
        sb.appendLine("    STATE_REVOKED_OR_REPLAY = -4,")
        sb.appendLine("    INTERNAL_PANIC = -5,")
        sb.appendLine("};")
        sb.appendLine()
    }

    if (allCabi.isNotEmpty()) {
        sb.appendLine("extern \"C\" {")
        allCabi.forEach { sb.appendLine("${sig(it.cabi!!.value, it.ret, it.params, false, it.cabi!!.fallible)};") }
        sb.appendLine("}").appendLine()
    }

    if (lifecycleLines.isNotEmpty()) {
        sb.appendLine("extern \"C\" {")
        lifecycleLines.forEach { sb.appendLine(it) }
        sb.appendLine("}").appendLine()
    }

    if (allJni.isNotEmpty()) {
        sb.appendLine("namespace {")
        allJni.forEach { sb.appendLine(thunk(it)) }
        sb.appendLine()

        for (spec in cppSpecs) {
            val cppIdx = spec.enums.indexOf("CPP")
            val holder = spec.holders[cppIdx]
            val specJni = spec.methods.filter { it.jni != null }
            if (specJni.isEmpty()) continue
            val tableVar = "kRegistrations_${spec.ifaceName}"
            val holderVar = "kHolder_${spec.ifaceName}"
            sb.appendLine("    const char* $holderVar = \"$holder\";")
            sb.appendLine("    const JNINativeMethod ${tableVar}[] = {")
            specJni.forEach {
                sb.appendLine("        {const_cast<char*>(\"${it.name}\"), const_cast<char*>(\"${it.jniSig()}\"), reinterpret_cast<void*>(${it.jni!!.thunk})},")
            }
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
                sb.appendLine("        jint rc = env->RegisterNatives(cls, $tableVar, sizeof($tableVar) / sizeof(${tableVar}[0]));")
                sb.appendLine("        env->DeleteLocalRef(cls);")
                sb.appendLine("        if (rc < 0) return -1;")
                sb.appendLine("    }")
            }
        }
        sb.appendLine("    return JNI_VERSION_24;")
        sb.appendLine("}")
    }

    return sb.toString()
}
