package dev.sweety.processor

import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import dev.sweety.nativeapi.ComptimeTable
import dev.sweety.nativeapi.ComptimeTables
import dev.sweety.nativeapi.NativeStruct

private data class FieldLayout(
    val name: String,
    val size: Int,
    val align: Int,
    val offset: Long,
    val javaType: String,
    val valueLayout: String,
    val rustType: String,
)

private fun alignUp(v: Long, align: Int): Long {
    val a = align.toLong()
    return (v + a - 1) / a * a
}

private fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0

internal fun processStructsAndTables(
    resolver: Resolver,
    codeGen: CodeGenerator,
    logger: KSPLogger,
): List<String> {
    val rustBlocks = mutableListOf<String>()

    val structs = resolver.getSymbolsWithAnnotation(NativeStruct::class.qualifiedName!!)
        .filterIsInstance<KSClassDeclaration>()
        .toList()
    for (cls in structs) {
        val block = emitNativeStruct(cls, codeGen, logger)
        if (block != null) {
            rustBlocks += block
        }
    }

    val tableHolders = (
        resolver.getSymbolsWithAnnotation(ComptimeTable::class.qualifiedName!!).toList() +
            resolver.getSymbolsWithAnnotation(ComptimeTables::class.qualifiedName!!).toList()
        )
        .filterIsInstance<KSClassDeclaration>()
        .distinctBy { it.qualifiedName?.asString() }
    for (cls in tableHolders) {
        rustBlocks += emitComptimeTables(cls, codeGen, logger)
    }

    return rustBlocks
}

private fun emitNativeStruct(
    cls: KSClassDeclaration,
    codeGen: CodeGenerator,
    logger: KSPLogger,
): String? {
    val pkg = cls.packageName.asString()
    val name = cls.simpleName.asString()
    val ann = cls.annotations.first { it.shortName.asString() == "NativeStruct" }
    val requestedAlign = (ann.arguments.firstOrNull { it.name?.asString() == "align" }?.value as? Int) ?: 8

    if (!isPowerOfTwo(requestedAlign)) {
        logger.error("@NativeStruct align must be a power of two, got $requestedAlign", cls)
        return null
    }

    val fields = mutableListOf<FieldLayout>()
    var cursor = 0L
    var maxAlign = requestedAlign.coerceAtLeast(1)

    for (prop in cls.getDeclaredProperties()) {
        val propName = prop.simpleName.asString()
        val qn = prop.type.resolve().declaration.qualifiedName?.asString()
        val (size, align, javaT, vl, rustT) = when (qn) {
            "kotlin.Long", "java.lang.Long" -> listOf(8, 8, "long", "JAVA_LONG", "i64")
            "kotlin.Int", "java.lang.Integer" -> listOf(4, 4, "int", "JAVA_INT", "i32")
            "kotlin.Float", "java.lang.Float" -> listOf(4, 4, "float", "JAVA_FLOAT", "f32")
            "kotlin.Double", "java.lang.Double" -> listOf(8, 8, "double", "JAVA_DOUBLE", "f64")
            "kotlin.Short", "java.lang.Short" -> listOf(2, 2, "short", "JAVA_SHORT", "i16")
            "kotlin.Byte", "java.lang.Byte" -> listOf(1, 1, "byte", "JAVA_BYTE", "i8")
            else -> {
                logger.error("@NativeStruct supports only fixed primitives, got $qn on $propName", prop)
                continue
            }
        }
        val sz = size as Int
        val al = align as Int
        if (al > maxAlign) maxAlign = al
        val off = alignUp(cursor, al)
        fields += FieldLayout(propName, sz, al, off, javaT as String, vl as String, rustT as String)
        cursor = off + sz
    }

    val totalSize = alignUp(cursor, maxAlign)

    val layoutEntries = mutableListOf<String>()
    var prevEnd = 0L
    for (f in fields) {
        if (f.offset > prevEnd) {
            layoutEntries += "MemoryLayout.paddingLayout(${f.offset - prevEnd})"
        }
        layoutEntries += "ValueLayout.${f.valueLayout}.withName(\"${f.name}\")"
        prevEnd = f.offset + f.size
    }
    if (totalSize > prevEnd) {
        layoutEntries += "MemoryLayout.paddingLayout(${totalSize - prevEnd})"
    }

    val offsetsJava = fields.joinToString("\n") {
        "    public static final long OFFSET_${it.name} = ${it.offset}L;"
    }
    val accessorsJava = fields.joinToString("\n\n") { f ->
        val pascal = f.name.replaceFirstChar { c -> c.uppercase() }
        """
    public static ${f.javaType} get$pascal(MemorySegment seg, long baseOffset) {
        return seg.get(ValueLayout.${f.valueLayout}, baseOffset + OFFSET_${f.name});
    }

    public static void set$pascal(MemorySegment seg, long baseOffset, ${f.javaType} value) {
        seg.set(ValueLayout.${f.valueLayout}, baseOffset + OFFSET_${f.name}, value);
    }""".trimEnd()
    }

    val javaSrc = """
package $pkg;

import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;

// Generated by NativeApiProcessor (@NativeStruct). Do not edit.
public final class ${name}Layout {
    public static final long BYTE_SIZE = ${totalSize}L;
$offsetsJava
    public static final StructLayout LAYOUT = MemoryLayout.structLayout(
        ${layoutEntries.joinToString(",\n        ")}
    );

    private ${name}Layout() {}

$accessorsJava
}
""".trimIndent() + "\n"

    val ksFile = cls.containingFile
    val deps = if (ksFile != null) Dependencies(false, ksFile) else Dependencies(false)
    codeGen.createNewFile(deps, pkg, "${name}Layout", "java")
        .use { it.write(javaSrc.toByteArray()) }

    val rustFields = fields.joinToString("\n") { "    pub ${it.name}: ${it.rustType}," }
    val rustAsserts = fields.joinToString("\n") {
        "    assert!(core::mem::offset_of!($name, ${it.name}) == ${it.offset});"
    }

    return """
#[allow(non_snake_case)]
#[repr(C, align($maxAlign))]
pub struct $name {
$rustFields
}

const _: () = {
    assert!(core::mem::size_of::<$name>() == $totalSize);
$rustAsserts
};
""".trimIndent()
}

private fun formatFloatJava(v: Float): String = when {
    v.isNaN() -> "Float.NaN"
    v == Float.POSITIVE_INFINITY -> "Float.POSITIVE_INFINITY"
    v == Float.NEGATIVE_INFINITY -> "Float.NEGATIVE_INFINITY"
    else -> "${v}f"
}

private fun formatFloatRust(v: Float): String = when {
    v.isNaN() -> "f32::NAN"
    v == Float.POSITIVE_INFINITY -> "f32::INFINITY"
    v == Float.NEGATIVE_INFINITY -> "f32::NEG_INFINITY"
    else -> "${v}f32"
}

private fun formatDoubleJava(v: Double): String = when {
    v.isNaN() -> "Double.NaN"
    v == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
    v == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
    else -> "$v"
}

private fun formatDoubleRust(v: Double): String = when {
    v.isNaN() -> "f64::NAN"
    v == Double.POSITIVE_INFINITY -> "f64::INFINITY"
    v == Double.NEGATIVE_INFINITY -> "f64::NEG_INFINITY"
    else -> "${v}f64"
}

private fun emitComptimeTables(cls: KSClassDeclaration, codeGen: CodeGenerator, logger: KSPLogger): String {
    val pkg = cls.packageName.asString()
    val name = cls.simpleName.asString()

    val tableAnns = mutableListOf<KSAnnotation>()
    for (ann in cls.annotations) {
        when (ann.shortName.asString()) {
            "ComptimeTable" -> tableAnns += ann
            "ComptimeTables" -> {
                @Suppress("UNCHECKED_CAST")
                val nested = ann.arguments.firstOrNull { it.name?.asString() == "value" }?.value as? List<KSAnnotation>
                if (nested != null) tableAnns += nested
            }
        }
    }

    val javaConsts = StringBuilder()
    val rustConsts = StringBuilder()

    for (ann in tableAnns) {
        val tableName = ann.arguments.first { it.name?.asString() == "name" }.value as String
        val ints = (ann.arguments.firstOrNull { it.name?.asString() == "ints" }?.value as? List<*>) ?: emptyList<Any>()
        val longs = (ann.arguments.firstOrNull { it.name?.asString() == "longs" }?.value as? List<*>) ?: emptyList<Any>()
        val floats = (ann.arguments.firstOrNull { it.name?.asString() == "floats" }?.value as? List<*>) ?: emptyList<Any>()
        val doubles = (ann.arguments.firstOrNull { it.name?.asString() == "doubles" }?.value as? List<*>) ?: emptyList<Any>()

        when {
            ints.isNotEmpty() -> {
                javaConsts.appendLine("    public static final int[] $tableName = { ${ints.joinToString(", ")} };")
                rustConsts.appendLine("pub const $tableName: [i32; ${ints.size}] = [${ints.joinToString(", ")}];")
            }
            longs.isNotEmpty() -> {
                javaConsts.appendLine("    public static final long[] $tableName = { ${longs.joinToString(", ") { "${it}L" }} };")
                rustConsts.appendLine("pub const $tableName: [i64; ${longs.size}] = [${longs.joinToString(", ")}];")
            }
            floats.isNotEmpty() -> {
                val fList = floats.map { (it as Number).toFloat() }
                javaConsts.appendLine("    public static final float[] $tableName = { ${fList.joinToString(", ") { formatFloatJava(it) }} };")
                rustConsts.appendLine("pub const $tableName: [f32; ${fList.size}] = [${fList.joinToString(", ") { formatFloatRust(it) }}];")
            }
            doubles.isNotEmpty() -> {
                val dList = doubles.map { (it as Number).toDouble() }
                javaConsts.appendLine("    public static final double[] $tableName = { ${dList.joinToString(", ") { formatDoubleJava(it) }} };")
                rustConsts.appendLine("pub const $tableName: [f64; ${dList.size}] = [${dList.joinToString(", ") { formatDoubleRust(it) }}];")
            }
        }
    }

    val javaSrc = """
package $pkg;

// Generated by NativeApiProcessor (@ComptimeTable). Do not edit.
public final class ${name}Tables {
$javaConsts
    private ${name}Tables() {}
}
""".trimIndent() + "\n"

    val ksFile = cls.containingFile
    val deps = if (ksFile != null) Dependencies(false, ksFile) else Dependencies(false)
    codeGen.createNewFile(deps, pkg, "${name}Tables", "java")
        .use { it.write(javaSrc.toByteArray()) }

    return rustConsts.toString().trimEnd()
}
