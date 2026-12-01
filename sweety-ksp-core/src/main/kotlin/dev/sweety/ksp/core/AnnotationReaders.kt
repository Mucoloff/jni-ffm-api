package dev.sweety.ksp.core

import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSType
import kotlin.reflect.KClass

/**
 * Utility functions for reading annotation metadata and attributes cleanly from KSP AST nodes.
 */
object AnnotationReaders {

    fun findAnnotation(annotated: KSAnnotated, annotationClass: KClass<out Annotation>): KSAnnotation? {
        val qName = annotationClass.qualifiedName ?: return null
        return findAnnotation(annotated, qName)
    }

    fun findAnnotation(annotated: KSAnnotated, qualifiedName: String): KSAnnotation? {
        val simpleName = qualifiedName.substringAfterLast('.')
        return annotated.annotations.find {
            val decl = it.annotationType.resolve().declaration
            decl.qualifiedName?.asString() == qualifiedName || decl.simpleName.asString() == simpleName
        }
    }

    fun hasAnnotation(annotated: KSAnnotated, annotationClass: KClass<out Annotation>): Boolean {
        return findAnnotation(annotated, annotationClass) != null
    }

    fun hasAnnotation(annotated: KSAnnotated, qualifiedName: String): Boolean {
        return findAnnotation(annotated, qualifiedName) != null
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> getArgument(annotation: KSAnnotation, name: String, defaultValue: T? = null): T? {
        val arg = annotation.arguments.find { it.name?.asString() == name } ?: return defaultValue
        val value = arg.value ?: return defaultValue
        return value as? T ?: defaultValue
    }

    fun getString(annotation: KSAnnotation, name: String, defaultValue: String = ""): String {
        return getArgument(annotation, name, defaultValue) ?: defaultValue
    }

    fun getBoolean(annotation: KSAnnotation, name: String, defaultValue: Boolean = false): Boolean {
        return getArgument(annotation, name, defaultValue) ?: defaultValue
    }

    fun getInt(annotation: KSAnnotation, name: String, defaultValue: Int = 0): Int {
        val v = getArgument<Any>(annotation, name, defaultValue)
        return when (v) {
            is Number -> v.toInt()
            else -> defaultValue
        }
    }

    fun getKSType(annotation: KSAnnotation, name: String): KSType? {
        return getArgument<KSType>(annotation, name)
    }

    @Suppress("UNCHECKED_CAST")
    fun getKSTypeList(annotation: KSAnnotation, name: String): List<KSType> {
        val list = getArgument<List<*>>(annotation, name) ?: return emptyList()
        return list.filterIsInstance<KSType>()
    }
}
