package dev.sweety.nativeapi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a type as an algebraic sum type (tagged union / enum / sealed hierarchy).
 * KSP generates Kotlin sealed hierarchy or Java record variants with tag(),
 * exhaustive match(...), and AbstractBuffer codec helpers.
 */
@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
public @interface SumType {
    boolean generateMatch() default true;
    boolean nativeStruct() default false;
}
