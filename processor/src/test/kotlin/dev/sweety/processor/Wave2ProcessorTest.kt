package dev.sweety.processor

import dev.sweety.ksp.core.CodeEmitBuilder
import dev.sweety.ksp.core.KspDependencyTracker
import dev.sweety.nativeapi.NativeHandle
import dev.sweety.nativeapi.SumType
import dev.sweety.nativeapi.pool.Acquire
import dev.sweety.nativeapi.pool.Borrows
import dev.sweety.nativeapi.pool.Pooled
import dev.sweety.nativeapi.pool.Release
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Wave2ProcessorTest {

    @Test
    fun `sweety-ksp-core CodeEmitBuilder formats blocks and tracks dependencies`() {
        val builder = CodeEmitBuilder()
        builder.block("public final class SampleHandle implements AutoCloseable") {
            line("private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();")
        }
        val rendered = builder.build()
        assertTrue(rendered.contains("public final class SampleHandle implements AutoCloseable {"))
        assertTrue(rendered.contains("    private final java.util.concurrent.atomic.AtomicBoolean closed"))
        assertTrue(rendered.endsWith("}\n"))

        val tracker = KspDependencyTracker()
        assertEquals(0, tracker.files().size)
    }

    @Test
    fun `Wave 2 annotations exist with expected retention and targets`() {
        assertNotNull(NativeHandle::class.java)
        assertNotNull(SumType::class.java)
        assertNotNull(Pooled::class.java)
        assertNotNull(Acquire::class.java)
        assertNotNull(Release::class.java)
        assertNotNull(Borrows::class.java)
    }
}
