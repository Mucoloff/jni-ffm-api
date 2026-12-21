package dev.sweety.processor

import dev.sweety.nativeapi.Core
import dev.sweety.nativegen.spi.NativeMethod
import dev.sweety.nativegen.spi.NativeType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeEmittersTest {

    private fun simpleMathSpec(fallible: Boolean = false): NativeApiSpec = NativeApiSpec(
        ifaceName = "MathNative",
        pkg = "dev.sweety.test",
        coreType = "MathCore",
        names = listOf("Cpp", "Rust"),
        enums = listOf("CPP", "RUST"),
        methods = listOf(
            NativeMethod(
                name = "add",
                ret = NativeType.LONG,
                params = listOf(NativeType.LONG, NativeType.INT),
                jni = createJni("jni_add", critical = false),
                cabi = createCabi("nat_add", critical = false, fallible = fallible),
                strategy = null,
                customId = null,
                engineName = "add",
                ifaceMethod = false,
                target = null,
                core = null,
            ),
        ),
        holders = listOf("dev/sweety/test/CppNatives", "dev/sweety/test/RustNatives"),
        coreModule = "crate::math::",
    )

    private fun coreLifecycleSpec(): NativeApiSpec = NativeApiSpec(
        ifaceName = "HashNative",
        pkg = "dev.sweety.test",
        coreType = "Fnv",
        names = listOf("Cpp", "Rust"),
        enums = listOf("CPP", "RUST"),
        methods = listOf(
            NativeMethod(
                name = "create",
                ret = NativeType.PTR,
                params = emptyList(),
                jni = createJni("jni_create", critical = false),
                cabi = createCabi("nat_fnv_new", critical = false),
                strategy = null,
                customId = null,
                engineName = "create",
                ifaceMethod = false,
                target = null,
                core = Core.Op.NEW,
            ),
            NativeMethod(
                name = "free",
                ret = NativeType.VOID,
                params = listOf(NativeType.PTR),
                jni = createJni("jni_free", critical = false),
                cabi = createCabi("nat_fnv_free", critical = false),
                strategy = null,
                customId = null,
                engineName = "free",
                ifaceMethod = false,
                target = null,
                core = Core.Op.FREE,
            ),
            NativeMethod(
                name = "update",
                ret = NativeType.VOID,
                params = listOf(NativeType.PTR, NativeType.PTR, NativeType.LONG),
                jni = createJni("jni_update", critical = false),
                cabi = createCabi("nat_fnv_update", critical = false),
                strategy = null,
                customId = null,
                engineName = "update",
                ifaceMethod = false,
                target = null,
                core = Core.Op.UPDATE,
            ),
            NativeMethod(
                name = "digest",
                ret = NativeType.LONG,
                params = listOf(NativeType.PTR),
                jni = createJni("jni_digest", critical = false),
                cabi = createCabi("nat_fnv_digest", critical = false),
                strategy = null,
                customId = null,
                engineName = "digest",
                ifaceMethod = false,
                target = null,
                core = Core.Op.DIGEST,
            ),
            NativeMethod(
                name = "reset",
                ret = NativeType.VOID,
                params = listOf(NativeType.PTR),
                jni = createJni("jni_reset", critical = false),
                cabi = createCabi("nat_fnv_reset", critical = false),
                strategy = null,
                customId = null,
                engineName = "reset",
                ifaceMethod = false,
                target = null,
                core = Core.Op.RESET,
            ),
        ),
        holders = listOf("dev/sweety/test/CppNatives", "dev/sweety/test/RustNatives"),
        coreModule = "crate::fnv::",
    )

    private fun targetOf(m: NativeMethod): String =
        m.cabi?.value ?: m.target ?: error("no target for ${m.name}")

    @Test
    fun cppOmitsEmptyExternCWhenNoCoreMethods() {
        val out = emitCppNative(listOf(simpleMathSpec()), emptyList(), ::targetOf)
        assertFalse(out.contains("extern \"C\" {\n}"), "should not emit empty extern \"C\" block")
    }

    @Test
    fun cppEmitsNoexceptAndZeroTryCatchAndDeleteLocalRef() {
        val out = emitCppNative(listOf(coreLifecycleSpec()), emptyList(), ::targetOf)
        assertTrue(out.contains("noexcept"), "should emit noexcept on generated C++ functions")
        assertFalse(out.contains("try {"), "must not emit try/catch in C++")
        assertFalse(out.contains("catch ("), "must not emit try/catch in C++")
        assertTrue(out.contains("env->DeleteLocalRef(cls);"), "JNI_OnLoad must release local class ref")
        assertTrue(out.contains("if (p0) delete static_cast<Fnv*>(p0);"), "FREE must remain null-guarded")
        assertFalse(out.contains("enum class CabiStatus"), "CabiStatus should only be emitted when fallible=true")
    }

    @Test
    fun rustEmitsMinimalImportsAndZeroCatchUnwind() {
        val out = emitRustNative(listOf(simpleMathSpec()), emptyList(), emptyList(), ::targetOf)
        assertFalse(out.contains("catch_unwind"), "must not emit catch_unwind in Rust")
        assertFalse(out.contains("JByteArray"), "unused JByteArray import should be omitted")
        assertFalse(out.contains("JLongArray"), "unused JLongArray import should be omitted")
        assertFalse(out.contains("ReleaseMode"), "unused ReleaseMode import should be omitted")
        assertFalse(out.contains("jfloat"), "unused jfloat import should be omitted")
        assertFalse(out.contains("jdouble"), "unused jdouble import should be omitted")
        assertFalse(out.contains("jshort"), "unused jshort import should be omitted")
        assertFalse(out.contains("jlongArray"), "unused jlongArray import should be omitted")
        assertFalse(out.contains("pub enum CabiStatus"), "CabiStatus should only be emitted when fallible=true")
    }

    @Test
    fun rustNullGuardsOnlyFree() {
        val out = emitRustNative(listOf(coreLifecycleSpec()), emptyList(), emptyList(), ::targetOf)
        val freeLine = out.lines().first { it.contains("fn nat_fnv_free") }
        val updateLine = out.lines().first { it.contains("fn nat_fnv_update") }
        val digestLine = out.lines().first { it.contains("fn nat_fnv_digest") }
        val resetLine = out.lines().first { it.contains("fn nat_fnv_reset") }
        assertTrue(freeLine.contains("if !h.is_null()"), "FREE must be null-guarded")
        assertFalse(updateLine.contains("if h.is_null()"), "UPDATE hot path must not null-guard h")
        assertFalse(digestLine.contains("if h.is_null()"), "DIGEST hot path must not null-guard h")
        assertFalse(resetLine.contains("if h.is_null()"), "RESET hot path must not null-guard h")
    }

    @Test
    fun fallibleMethodEmitsCabiStatusAndOutPointerInCppAndRust() {
        val spec = simpleMathSpec(fallible = true)

        val cpp = emitCppNative(listOf(spec), emptyList(), ::targetOf)
        assertTrue(cpp.contains("enum class CabiStatus : int32_t"), "C++ should emit CabiStatus enum")
        assertTrue(cpp.contains("int32_t nat_add(int64_t, int32_t, uint64_t*) noexcept;"), "C++ forward decl should return int32_t with out-ptr")
        assertTrue(cpp.contains("uint64_t out{};"), "C++ thunk should allocate stack out-slot")
        assertTrue(cpp.contains("int32_t rc = nat_add("), "C++ thunk should capture status code")
        assertTrue(cpp.contains("if (rc != 0) return 0;"), "C++ thunk should guard non-zero status")

        val rust = emitRustNative(listOf(spec), emptyList(), emptyList(), ::targetOf)
        assertTrue(rust.contains("#[repr(i32)]"), "Rust should emit repr(i32) CabiStatus")
        assertTrue(rust.contains("pub enum CabiStatus"), "Rust should emit CabiStatus enum")
        assertTrue(rust.contains("let mut out = Default::default();"), "Rust thunk should allocate stack out-slot")
        assertTrue(rust.contains("let rc = nat_add("), "Rust thunk should capture status code")
        assertTrue(rust.contains("if rc != 0 { return 0; }"), "Rust thunk should guard non-zero status")
    }

    private fun cabiOnlySpec(): NativeApiSpec = NativeApiSpec(
        ifaceName = "GeomNative",
        pkg = "dev.sweety.test",
        coreType = "GeomCore",
        names = listOf("Cpp", "Rust"),
        enums = listOf("CPP", "RUST"),
        methods = listOf(
            NativeMethod(
                name = "distance",
                ret = NativeType.DOUBLE,
                params = listOf(NativeType.DOUBLE, NativeType.DOUBLE),
                jni = null,
                cabi = createCabi("nat_distance", critical = false),
                strategy = null,
                customId = null,
                engineName = "distance",
                ifaceMethod = false,
                target = null,
                core = null,
            ),
        ),
        holders = listOf("dev/sweety/test/CppNatives", "dev/sweety/test/RustNatives"),
        coreModule = "crate::geom::",
    )

    @Test
    fun rustOmitsJniBoilerplateWhenNoJniMethods() {
        val spec = cabiOnlySpec()
        assertTrue(emitRustNative(listOf(spec), emptyList(), emptyList(), ::targetOf).isEmpty(), "pure FFM Rust with no extras should emit empty string")

        val withExtras = emitRustNative(listOf(spec), listOf("// struct extra"), emptyList(), ::targetOf)
        assertTrue(withExtras.contains("// struct extra"), "extras should still be emitted")
        assertFalse(withExtras.contains("use jni::"), "must not emit jni imports when no @Jni methods exist")
        assertFalse(withExtras.contains("HOLDER_CLASS_"), "must not emit HOLDER_CLASS_ when no @Jni methods exist")
        assertFalse(withExtras.contains("registrations_"), "must not emit registrations_ when no @Jni methods exist")
        assertFalse(withExtras.contains("JNI_OnLoad"), "must not emit JNI_OnLoad when no @Jni methods exist")
    }

    @Test
    fun cppOmitsJniBoilerplateWhenNoJniMethods() {
        val spec = cabiOnlySpec()
        assertTrue(emitCppNative(listOf(spec), emptyList(), ::targetOf).isEmpty(), "pure FFM C++ with no @Core should emit empty string")
    }
}
