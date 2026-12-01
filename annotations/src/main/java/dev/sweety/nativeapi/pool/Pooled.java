package dev.sweety.nativeapi.pool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a type whose instances are managed by an object or segment pool.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
public @interface Pooled {
    Class<?> pool() default void.class;
    int initialCapacity() default 16;
    int maxCapacity() default 256;
}
