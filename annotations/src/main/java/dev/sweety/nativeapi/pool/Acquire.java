package dev.sweety.nativeapi.pool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method that acquires or transfers ownership of a pooled resource.
 * The caller is responsible for releasing it via a matching {@link Release} or try-with-resources.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
public @interface Acquire {
    String releaseMethod() default "release";
}
