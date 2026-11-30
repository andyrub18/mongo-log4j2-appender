package io.github.andyrub18.helpers

import java.lang.reflect.AccessibleObject
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KProperty1
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaMethod

/** One property stored for a logged object: its name in the document, and how to read it. */
internal class PropertyReader(val name: String, private val reader: (Any) -> Any?) {
    fun read(target: Any): Any? = reader(target)
}

private val readerCache = ConcurrentHashMap<Class<*>, List<PropertyReader>>()

/**
 * The properties stored for an object of [type], worked out once per class.
 *
 * Kotlin classes are read through Kotlin reflection, which lists their public properties. For a Java
 * class that view shows only fields, and a POJO or record keeps its fields private, so Java classes are
 * read through their record components, or else their public getters and public fields.
 *
 * Two kinds of Java class stay on the Kotlin view: exceptions, which it stores as their message and cause,
 * and classes of the JDK itself, whose getters can have side effects (`URL.getContent()` opens a
 * connection) and must not run on the logging thread. Of the JDK classes only map entries and exceptions
 * get this far; `toBsonValue` stores the others as their `toString()`.
 */
internal fun propertyReaders(type: Class<*>): List<PropertyReader> =
    readerCache.getOrPut(type) {
        val kotlinView = type.isAnnotationPresent(Metadata::class.java) ||
                Throwable::class.java.isAssignableFrom(type) ||
                type.isJdkClass()
        if (kotlinView) kotlinPropertyReaders(type) else javaPropertyReaders(type)
    }

/** Loaded by the boot or platform class loader: part of the JDK, not of the application or a library. */
internal fun Class<*>.isJdkClass(): Boolean =
    classLoader == null || classLoader === ClassLoader.getPlatformClassLoader()

private fun kotlinPropertyReaders(type: Class<*>): List<PropertyReader> =
    type.kotlin.memberProperties
        .asSequence()
        .filter { p ->
            p.visibility == KVisibility.PUBLIC &&
                    p.getter.visibility == KVisibility.PUBLIC &&
                    (p.getter.javaMethod?.let { m -> Modifier.isPublic(m.modifiers) } ?: true)
        }
        .filterIsInstance<KProperty1<Any, *>>()
        .map { p -> PropertyReader(p.name) { target -> p.get(target) } }
        .toList()

/** Record components, or else public getters plus public fields; in name order, as Kotlin lists properties. */
private fun javaPropertyReaders(type: Class<*>): List<PropertyReader> {
    val readers = HashMap<String, PropertyReader>()
    if (type.isRecord) {
        for (component in type.recordComponents) {
            val accessor = component.accessor
            if (accessor.canBeCalled()) readers[component.name] = PropertyReader(component.name) { accessor.invoke(it) }
        }
    } else {
        for (method in type.methods) {
            if (Modifier.isStatic(method.modifiers) || method.isBridge) continue
            if (method.declaringClass == Any::class.java) continue // getClass()
            val name = method.getterPropertyName() ?: continue
            if (name !in readers && method.canBeCalled()) readers[name] = PropertyReader(name) { method.invoke(it) }
        }
        // For classes that expose state without getters; a getter of the same name wins
        for (field in type.fields) {
            if (Modifier.isStatic(field.modifiers) || field.name in readers) continue
            if (field.canBeCalled()) readers[field.name] = PropertyReader(field.name) { field.get(it) }
        }
    }
    return readers.values.sortedBy { it.name }
}

/** The property a JavaBeans getter reads (`getName()` → name, `isPaid()` → paid, `getURL()` → URL), or null. */
private fun Method.getterPropertyName(): String? {
    if (parameterCount != 0) return null
    val suffix = when {
        name.startsWith("get") && returnType != Void.TYPE -> name.substring(3)
        name.startsWith("is") && (returnType == Boolean::class.javaPrimitiveType ||
                returnType == Boolean::class.javaObjectType) -> name.substring(2)
        else -> return null
    }
    if (suffix.isEmpty() || suffix[0].isLowerCase()) return null
    // JavaBeans naming: getURL() reads "URL", getUrl() reads "url"
    return if (suffix.length > 1 && suffix[1].isUpperCase()) suffix else suffix.replaceFirstChar { it.lowercaseChar() }
}

/**
 * Whether reflection may use this public member. One declared in a class that isn't public
 * (package-private, or nested and private) needs setAccessible first, which succeeds for application
 * classes on the class path; a member it fails on is skipped.
 */
private fun <T> T.canBeCalled(): Boolean where T : AccessibleObject, T : Member =
    Modifier.isPublic(declaringClass.modifiers) || trySetAccessible()
