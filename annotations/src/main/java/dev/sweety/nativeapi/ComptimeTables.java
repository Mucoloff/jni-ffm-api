package dev.sweety.nativeapi;

import java.lang.annotation.*;

@Documented
@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.TYPE)
public @interface ComptimeTables {
    ComptimeTable[] value();
}
