package dev.sweety;

/** How the JVM reaches the native code: classic JNI stubs, or the Foreign Function & Memory API. */
public enum Binding {
    /** JNI: native methods bound via RegisterNatives or ACC_NATIVE stubs. */
    JNI,

    /** FFM / Panama: java.lang.foreign downcall handles, no JNI stubs. */
    FFM,

    /** Dual: prefers FFM / Panama, falling back to JNI if FFM is unavailable. */
    DUAL;
}
