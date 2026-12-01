package dev.sweety.nativeapi;

import java.lang.annotation.*;

/**
 * Declares a fixed-layout primitive C-ABI struct shared between Java Panama FFM
 * and Rust (#[repr(C)]). KSP generates <Name>Layout (MemoryLayout + VarHandle
 * offsets) and Rust #[repr(C)] + compile-time size_of/offset_of assertions.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
public @interface NativeStruct {
    int align() default 8;
}
