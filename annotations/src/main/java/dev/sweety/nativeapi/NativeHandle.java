package dev.sweety.nativeapi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an interface or class as representing a native resource handle.
 * KSP generates a thread-safe AutoCloseable wrapper with Cleaner registration,
 * AtomicBoolean closed state, and StampedLock synchronization around native calls.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
public @interface NativeHandle {
    String freeSymbol();
    String createSymbol() default "";
    boolean cleanable() default true;
}
