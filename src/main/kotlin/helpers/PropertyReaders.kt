package io.github.andyrub18.helpers

import java.lang.reflect.AccessibleObject
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmProperty
import kotlin.metadata.KmType
import kotlin.metadata.MemberKind
import kotlin.metadata.Visibility
import kotlin.metadata.isConst
import kotlin.metadata.isValue
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.kind
import kotlin.metadata.visibility

/** One property stored for a logged object: its name in the document, and how to read it. */
internal class PropertyReader(val name: String, private val reader: (Any) -> Any?) {
    fun read(target: Any): Any? = reader(target)
}

private val readerCache = ConcurrentHashMap<Class<*>, List<PropertyReader>>()

/**
 * The properties stored for an object of [type], worked out once per class.
 *
 * Kotlin classes: the public properties their Kotlin metadata declares (see [kotlinPropertyReaders]), so names
 * and kinds are Kotlin's own. `isActive` stays `isActive`, a computed `val total get() = ...` is stored, and a
 * function such as `fun isExpired()` is never called, though in bytecode it looks like a getter. Java classes:
 * their record components, or else their public getters and public fields.
 *
 * Exceptions are stored as their message and cause, plus a Kotlin exception's own properties; JDK map entries
 * as their key and value. Other JDK classes never get here: their getters can have side effects
 * (`URL.getContent()` opens a connection), so `toBsonValue` stores them as their `toString()`.
 */
internal fun propertyReaders(type: Class<*>): List<PropertyReader> =
    readerCache.getOrPut(type) {
        when {
            type.isAnnotationPresent(Metadata::class.java) -> kotlinPropertyReaders(type) ?: javaPropertyReaders(type)
            Throwable::class.java.isAssignableFrom(type) -> THROWABLE_READERS
            type.isJdkClass() -> if (Map.Entry::class.java.isAssignableFrom(type)) MAP_ENTRY_READERS else emptyList()
            else -> javaPropertyReaders(type)
        }
    }

/** Loaded by the boot or platform class loader: part of the JDK, not of the application or a library. */
internal fun Class<*>.isJdkClass(): Boolean =
    classLoader == null || classLoader === ClassLoader.getPlatformClassLoader()

// java.lang.Throwable's properties as Kotlin sees them (kotlin.Throwable); a Java exception gets these alone
private val THROWABLE_READERS = listOf(
    PropertyReader("cause") { (it as Throwable).cause },
    PropertyReader("message") { (it as Throwable).message },
)

private val MAP_ENTRY_READERS = listOf(
    PropertyReader("key") { (it as Map.Entry<*, *>).key },
    PropertyReader("value") { (it as Map.Entry<*, *>).value },
)

/**
 * The public properties Kotlin declares for [type], in the order kotlin-reflect lists them: the class's own,
 * by name, then those of its Kotlin supertypes, by name. Null if [type]'s metadata doesn't describe a class
 * (a lambda, a file of top-level functions) or can't be read; the caller then falls back to getters.
 */
private fun kotlinPropertyReaders(type: Class<*>): List<PropertyReader>? {
    val own = type.kotlinClass()?.publicProperties() ?: return null
    val names = own.mapTo(HashSet()) { it.name }
    val inherited = type.supertypes()
        .flatMap { it.kotlinClass()?.publicProperties().orEmpty() }
        .filter { names.add(it.name) } // an override belongs to the subclass
        .mapNotNullTo(ArrayList()) { type.readerFor(it) }
    if (Throwable::class.java.isAssignableFrom(type)) THROWABLE_READERS.filterTo(inherited) { names.add(it.name) }
    return own.sortedBy { it.name }.mapNotNull { type.readerFor(it) } + inherited.sortedBy { it.name }
}

/** This class's Kotlin metadata, if it has some and it describes a class or object. */
private fun Class<*>.kotlinClass(): KmClass? {
    val metadata = getAnnotation(Metadata::class.java) ?: return null
    // Lenient: metadata written by a newer Kotlin compiler is still read, as far as it can be
    val read = runCatching { KotlinClassMetadata.readLenient(metadata) }.getOrNull()
    return (read as? KotlinClassMetadata.Class)?.kmClass
}

/** The properties kotlin-reflect's memberProperties listed: public, not extensions, not constants. */
private fun KmClass.publicProperties(): List<KmProperty> = properties.filter { p ->
    p.visibility == Visibility.PUBLIC && p.getter.visibility == Visibility.PUBLIC &&
            p.receiverParameterType == null && !p.isConst && p.kind != MemberKind.FAKE_OVERRIDE
}

/** Every superclass and interface, nearest first. */
private fun Class<*>.supertypes(): List<Class<*>> {
    val found = LinkedHashSet<Class<*>>()
    fun visit(c: Class<*>) {
        for (s in listOfNotNull(c.superclass) + c.interfaces) if (found.add(s)) visit(s)
    }
    visit(this)
    return found.toList()
}

/**
 * Reads [property] on objects of this class: through the getter its metadata names (`isActive()`, or a
 * mangled name such as `getPrice-abc123()` for a value class type), else through its field (`@JvmField`).
 */
private fun Class<*>.readerFor(property: KmProperty): PropertyReader? {
    val getter = property.getterSignature?.let { runCatching { getMethod(it.name) }.getOrNull() }
    val read: (Any) -> Any? = if (getter != null && getter.canBeCalled()) {
        { target -> getter.invoke(target) }
    } else {
        val field = property.fieldSignature?.let { runCatching { getField(it.name) }.getOrNull() }
        if (field == null || Modifier.isStatic(field.modifiers) || !field.canBeCalled()) return null
        { target -> field.get(target) }
    }

    // The getter of a value class property returns the underlying value: box it, so the property is stored as
    // the value class (Money -> { cents }), as kotlin-reflect returned it
    val valueClass = valueClassOf(property.returnType) ?: return PropertyReader(property.name, read)
    val box = valueClass.declaredMethods.firstOrNull { it.name == "box-impl" && it.parameterCount == 1 }
        ?.takeIf { it.canBeCalled() } ?: return PropertyReader(property.name, read)
    return PropertyReader(property.name) { target ->
        read(target)?.let { if (valueClass.isInstance(it)) it else box.invoke(null, it) }
    }
}

/** The class of a value class type (`@JvmInline value class Money`, `UInt`, `Duration`), or null for any other. */
private fun Class<*>.valueClassOf(type: KmType): Class<*>? {
    val name = (type.classifier as? KmClassifier.Class)?.name ?: return null
    // Metadata spells a class package/path/Outer.Inner; the JVM spells it package.path.Outer$Inner
    val pkg = name.substringBeforeLast('/', "").replace('/', '.')
    val simple = name.substringAfterLast('/').replace('.', '$')
    val binaryName = if (pkg.isEmpty()) simple else "$pkg.$simple"
    val cls = runCatching { Class.forName(binaryName, false, classLoader) }.getOrNull() ?: return null
    return cls.takeIf { it.kotlinClass()?.isValue == true }
}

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
