package dev.sweety.ksp.core

import com.google.devtools.ksp.symbol.KSFile

/**
 * Tracks KSFile dependencies for incremental compilation in KSP processors.
 */
class KspDependencyTracker {
    private val originatingFiles = linkedSetOf<KSFile>()

    fun track(file: KSFile?) {
        if (file != null) {
            originatingFiles.add(file)
        }
    }

    fun track(files: Iterable<KSFile>) {
        originatingFiles.addAll(files)
    }

    fun files(): Set<KSFile> = originatingFiles.toSet()

    fun asArray(): Array<KSFile> = originatingFiles.toTypedArray()
}
