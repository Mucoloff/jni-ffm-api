package dev.sweety.nativeapi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a parameter as an output pointer (*mut T in C-ABI / Rust).
 * When used with Cabi functions returning #[repr(i32)] CabiStatus, the FFM wrapper
 * allocates memory for the out-pointer, executes the call, verifies the status code,
 * and unwraps the output value.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.PARAMETER)
public @interface Out {
}
