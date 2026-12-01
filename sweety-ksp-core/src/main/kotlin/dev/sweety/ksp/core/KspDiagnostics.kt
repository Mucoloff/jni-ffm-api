package dev.sweety.ksp.core

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.KSNode

/**
 * Structured diagnostic reporter wrapping KSPLogger for clean errors, warnings, and info logs.
 */
class KspDiagnostics(private val logger: KSPLogger) {

    fun error(message: String, symbol: KSNode? = null) {
        logger.error(message, symbol)
    }

    fun warn(message: String, symbol: KSNode? = null) {
        logger.warn(message, symbol)
    }

    fun info(message: String, symbol: KSNode? = null) {
        logger.info(message, symbol)
    }

    fun require(condition: Boolean, message: () -> String, symbol: KSNode? = null): Boolean {
        if (!condition) {
            error(message(), symbol)
            return false
        }
        return true
    }
}
