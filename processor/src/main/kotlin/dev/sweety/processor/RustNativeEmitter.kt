package dev.sweety.processor

import dev.sweety.nativeapi.Core
import dev.sweety.nativegen.spi.NativeShape
import dev.sweety.nativegen.spi.NativeMethod as Method
import dev.sweety.nativegen.spi.NativeType as Kind

/**
 * Pure Rust native boundary emitter extracted from [NativeApiProcessor].
 * Emits minimal dynamic imports (zero warnings under `-D warnings`),
 * optional `#[repr(i32)] CabiStatus` for `@Cabi(fallible = true)`,
 * zero `catch_unwind` on hot paths, and null-guard only on `FREE`.
 */
internal fun emitRustNative(
    specs: List<NativeApiSpec>,
    extras: List<String>,
    nativeShapes: List<NativeShape>,
    targetOf: (Method) -> String,
): String {
    val rustSpecs = specs.filter { it.enums.contains("RUST") }
    if (rustSpecs.isEmpty() && extras.isEmpty()) return ""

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

    fun lifecycle(m: Method, core: String): String {
        val s = m.cabi!!.value
        return when (m.core!!) {
            Core.Op.NEW ->
                "#[no_mangle] pub extern \"C\" fn $s() -> *mut c_void { Box::into_raw(Box::new($core::new())) as *mut c_void }"
            Core.Op.FREE ->
                "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void) { if !h.is_null() { drop(Box::from_raw(h as *mut $core)); } }"
            Core.Op.UPDATE ->
                "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void, data: *mut c_void, len: usize) { let fnv = &mut *(h as *mut $core); if !data.is_null() && len != 0 { fnv.update(std::slice::from_raw_parts(data as *const u8, len)); } }"
            Core.Op.DIGEST ->
                "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void) -> u64 { (*(h as *const $core)).digest() }"
            Core.Op.RESET ->
                "#[no_mangle] pub unsafe extern \"C\" fn $s(h: *mut c_void) { (*(h as *mut $core)).reset(); }"
            Core.Op.HASH ->
                "#[no_mangle] pub unsafe extern \"C\" fn $s(data: *mut c_void, len: usize) -> u64 { if data.is_null() || len == 0 { $core::hash(&[]) } else { $core::hash(std::slice::from_raw_parts(data as *const u8, len)) } }"
        }
    }

    fun plainThunk(m: Method): String {
        val sigParams = m.params.mapIndexed { i, k -> ", p$i: ${jniType(k)}" }.joinToString("")
        val args = m.params.mapIndexed { i, k -> callArg(k, "p$i") }.joinToString(", ")
        val fallible = m.cabi?.fallible == true
        val (arrow, body) = if (fallible) {
            if (m.ret == Kind.VOID) {
                "" to "let _ = ${targetOf(m)}($args);"
            } else {
                val init = if (m.ret == Kind.PTR) "let mut out: *mut c_void = std::ptr::null_mut();" else "let mut out = Default::default();"
                val outArg = if (args.isEmpty()) "&mut out" else "$args, &mut out"
                " -> ${jniType(m.ret)}" to "$init let rc = ${targetOf(m)}($outArg); if rc != 0 { return 0; } out as ${jniType(m.ret)}"
            }
        } else {
            when (m.ret) {
                Kind.VOID -> "" to "${targetOf(m)}($args)"
                else -> " -> ${jniType(m.ret)}" to "${targetOf(m)}($args) as ${jniType(m.ret)}"
            }
        }
        return "unsafe extern \"system\" fn ${m.jni!!.thunk}(_e: JNIEnv, _c: JClass$sigParams)$arrow { $body }"
    }

    fun thunk(m: Method): String = if (m.customId == null) plainThunk(m)
    else (nativeShapes.firstOrNull { it.handles(m.customId!!, "rust") }
        ?: error("no NativeShape for id '${m.customId}' (rust)")).emitThunk(m, "rust")

    val allJni = rustSpecs.flatMap { it.methods.filter { m -> m.jni != null } }.distinctBy { it.jni!!.thunk }
    val lifecycleLines = rustSpecs.flatMap { spec ->
        spec.methods.filter { it.cabi != null && it.core != null }
            .map { lifecycle(it, spec.coreType) }
    }
    if (allJni.isEmpty() && lifecycleLines.isEmpty() && extras.isEmpty()) return ""

    val renderedThunks = allJni.map { thunk(it) }
    val combinedThunks = renderedThunks.joinToString("\n")
    val hasFallible = rustSpecs.any { spec -> spec.methods.any { it.cabi?.fallible == true } }

    val sb = StringBuilder()
    sb.appendLine("// Generated from @NativeApi by NativeApiProcessor. Do not edit.")
    if (allJni.isNotEmpty()) {
        // Minimal dynamic imports to compile cleanly under -D warnings
        val objImports = linkedSetOf("JClass")
        for (tok in listOf("JByteArray", "JLongArray", "ReleaseMode")) {
            if (combinedThunks.contains(tok)) objImports.add(tok)
        }

        val sysImports = linkedSetOf<String>()
        for (tok in listOf("jbyte", "jshort", "jint", "jlong", "jfloat", "jdouble", "jlongArray")) {
            val re = Regex("\\b$tok\\b")
            if (tok == "jint" || re.containsMatchIn(combinedThunks)) sysImports.add(tok)
        }
        sysImports.add("JNI_VERSION_24")

        if (objImports.size == 1) {
            sb.appendLine("use jni::objects::${objImports.first()};")
        } else {
            sb.appendLine("use jni::objects::{${objImports.joinToString(", ")}};")
        }
        sb.appendLine("use jni::sys::{${sysImports.joinToString(", ")}};")
        sb.appendLine("use jni::{JNIEnv, JavaVM, NativeMethod};")
    }
    if (allJni.isNotEmpty() || lifecycleLines.isNotEmpty()) {
        sb.appendLine("use std::os::raw::c_void;")
    }

    for (spec in rustSpecs) {
        if (spec.methods.any { it.cabi != null && it.core != null }) {
            sb.appendLine("use ${spec.coreModule}${spec.coreType};")
        }
    }
    if (allJni.isNotEmpty()) {
        sb.appendLine("use crate::cabi::*;")
    }
    sb.appendLine()

    if (hasFallible) {
        sb.appendLine("#[repr(i32)]")
        sb.appendLine("#[derive(Copy, Clone, Debug, PartialEq, Eq)]")
        sb.appendLine("pub enum CabiStatus {")
        sb.appendLine("    Ok = 0,")
        sb.appendLine("    NullPtr = -1,")
        sb.appendLine("    AuthOrSigFail = -2,")
        sb.appendLine("    BufferTooSmall = -3,")
        sb.appendLine("    StateRevokedOrReplay = -4,")
        sb.appendLine("    InternalPanic = -5,")
        sb.appendLine("}")
        sb.appendLine()
    }

    if (lifecycleLines.isNotEmpty()) {
        lifecycleLines.forEach { sb.appendLine(it) }
        sb.appendLine()
    }

    if (allJni.isNotEmpty()) {
        renderedThunks.forEach { sb.appendLine(it) }
        sb.appendLine()

        for (spec in rustSpecs) {
            val rustIdx = spec.enums.indexOf("RUST")
            val holder = spec.holders[rustIdx]
            val specJni = spec.methods.filter { it.jni != null }
            if (specJni.isEmpty()) continue
            val snakeName = spec.ifaceName.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
            val regFn = "registrations_$snakeName"
            val holderConst = "HOLDER_CLASS_${snakeName.uppercase()}"
            sb.appendLine("const $holderConst: &str = \"$holder\";")
            sb.appendLine("fn $regFn() -> [NativeMethod; ${specJni.size}] {")
            sb.appendLine("    [")
            specJni.forEach {
                sb.appendLine("        NativeMethod { name: \"${it.name}\".into(), sig: \"${it.jniSig()}\".into(), fn_ptr: ${it.jni!!.thunk} as *mut c_void },")
            }
            sb.appendLine("    ]")
            sb.appendLine("}")
            sb.appendLine()
        }

        sb.appendLine("#[no_mangle]")
        sb.appendLine("pub extern \"system\" fn JNI_OnLoad(vm: JavaVM, _r: *mut c_void) -> jint {")
        sb.appendLine("    let mut env = match vm.get_env() { Ok(e) => e, Err(_) => return -1 };")
        for (spec in rustSpecs) {
            val snakeName = spec.ifaceName.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
            val regFn = "registrations_$snakeName"
            val holderConst = "HOLDER_CLASS_${snakeName.uppercase()}"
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
    }

    if (extras.isNotEmpty()) {
        sb.appendLine()
        extras.forEach { sb.appendLine(it).appendLine() }
    }

    return sb.toString()
}
