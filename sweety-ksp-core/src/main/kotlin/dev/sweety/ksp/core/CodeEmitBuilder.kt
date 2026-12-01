package dev.sweety.ksp.core

/**
 * Fluent builder for generating code with automatic indentation and formatting.
 */
class CodeEmitBuilder(
    private val indentSize: Int = 4,
    private val indentChar: Char = ' '
) {
    private val buffer = StringBuilder()
    private var currentIndent = 0

    private val indentPrefix: String
        get() = indentChar.toString().repeat(currentIndent * indentSize)

    fun indent(): CodeEmitBuilder {
        currentIndent++
        return this
    }

    fun unindent(): CodeEmitBuilder {
        if (currentIndent > 0) currentIndent--
        return this
    }

    fun line(text: String = ""): CodeEmitBuilder {
        if (text.isEmpty()) {
            buffer.append('\n')
        } else {
            buffer.append(indentPrefix).append(text).append('\n')
        }
        return this
    }

    fun line(format: String, vararg args: Any?): CodeEmitBuilder {
        return line(String.format(format, *args))
    }

    fun block(header: String, body: CodeEmitBuilder.() -> Unit): CodeEmitBuilder {
        line("$header {")
        indent()
        this.body()
        unindent()
        line("}")
        return this
    }

    fun block(headerFormat: String, vararg args: Any?, body: CodeEmitBuilder.() -> Unit): CodeEmitBuilder {
        return block(String.format(headerFormat, *args), body)
    }

    fun statement(stmt: String): CodeEmitBuilder {
        val trimmed = stmt.trimEnd()
        return line(if (trimmed.endsWith(";")) trimmed else "$trimmed;")
    }

    fun raw(text: String): CodeEmitBuilder {
        buffer.append(text)
        return this
    }

    fun build(): String = buffer.toString()

    override fun toString(): String = build()
}
