package dev.sweety.nativeapi;

import java.lang.annotation.*;

/**
 * Emits a compile-time constant lookup table directly into Rust (`pub const`)
 * and Java (`public static final`), avoiding runtime initialization or parsing.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
@Repeatable(ComptimeTables.class)
public @interface ComptimeTable {
    String name();
    int[] ints() default {};
    long[] longs() default {};
    float[] floats() default {};
    double[] doubles() default {};
}
