package dev.sweety.processor

import dev.sweety.ksp.core.AnnotationReaders
import dev.sweety.ksp.core.CodeEmitBuilder
import dev.sweety.ksp.core.KspDependencyTracker
import dev.sweety.nativeapi.CabiStatus
import dev.sweety.nativeapi.NativeHandle
import dev.sweety.nativeapi.Out
import dev.sweety.nativeapi.SumType
import dev.sweety.nativeapi.pool.Acquire
import dev.sweety.nativeapi.pool.Borrows
import dev.sweety.nativeapi.pool.Pooled
import dev.sweety.nativeapi.pool.Release
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.lang.annotation.ElementType
import java.lang.annotation.RetentionPolicy
import java.lang.annotation.Target

class Wave2ProcessorComponentsTest {

    @Test
    fun `test NativeHandle annotation retention and targets`() {
        assertNotNull(NativeHandle::class.java)
        val retention = NativeHandle::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, retention.value)

        val target = NativeHandle::class.java.getAnnotation(Target::class.java)
        assertArrayEquals(arrayOf(ElementType.TYPE), target.value)
    }

    @Test
    fun `test SumType annotation retention and targets`() {
        assertNotNull(SumType::class.java)
        val retention = SumType::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, retention.value)

        val target = SumType::class.java.getAnnotation(Target::class.java)
        assertArrayEquals(arrayOf(ElementType.TYPE), target.value)
    }

    @Test
    fun `test Pool annotations retention and targets`() {
        val pooledRetention = Pooled::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, pooledRetention.value)
        val pooledTarget = Pooled::class.java.getAnnotation(Target::class.java)
        assertArrayEquals(arrayOf(ElementType.TYPE), pooledTarget.value)

        val acquireRetention = Acquire::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, acquireRetention.value)
        val acquireTarget = Acquire::class.java.getAnnotation(Target::class.java)
        assertTrue(acquireTarget.value.contains(ElementType.METHOD))

        val releaseRetention = Release::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, releaseRetention.value)
        val releaseTarget = Release::class.java.getAnnotation(Target::class.java)
        assertArrayEquals(arrayOf(ElementType.METHOD), releaseTarget.value)

        val borrowsRetention = Borrows::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, borrowsRetention.value)
        val borrowsTarget = Borrows::class.java.getAnnotation(Target::class.java)
        assertTrue(borrowsTarget.value.contains(ElementType.PARAMETER))
    }

    @Test
    fun `test CabiStatus enum codes and validation`() {
        assertEquals(0, CabiStatus.OK.code())
        assertEquals(-1, CabiStatus.NULL_PTR.code())
        assertEquals(-2, CabiStatus.AUTH_OR_SIG_FAIL.code())
        assertEquals(-3, CabiStatus.BUFFER_TOO_SMALL.code())
        assertEquals(-4, CabiStatus.STATE_REVOKED_OR_REPLAY.code())
        assertEquals(-5, CabiStatus.INTERNAL_PANIC.code())

        assertEquals(CabiStatus.OK, CabiStatus.fromCode(0))
        assertDoesNotThrow { CabiStatus.OK.checkOk() }
        assertThrows(IllegalStateException::class.java) { CabiStatus.NULL_PTR.checkOk() }
    }

    @Test
    fun `test Out annotation retention and targets`() {
        assertNotNull(Out::class.java)
        val retention = Out::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertEquals(RetentionPolicy.SOURCE, retention.value)

        val target = Out::class.java.getAnnotation(Target::class.java)
        assertArrayEquals(arrayOf(ElementType.PARAMETER), target.value)
    }
}
