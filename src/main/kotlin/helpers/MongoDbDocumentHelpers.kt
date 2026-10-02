package io.github.andyruban.helpers

import kotlinx.datetime.*
import kotlinx.datetime.TimeZone
import org.bson.*
import org.bson.types.Decimal128
import org.bson.types.ObjectId
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.iterator
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaMethod
import kotlin.time.Instant

/** Nesting levels converted before falling back to toString(); bounds cycles and very large object graphs. */
internal const val MAX_NESTING_DEPTH = 8

private fun toBsonArray(items: Iterable<*>, serializeObjects: Boolean, depth: Int): BsonArray =
    BsonArray().also { arr ->
        for (item in items) arr.add(item.toBsonValue(serializeObjects, depth + 1))
    }

private fun toBsonArray(items: Array<*>, serializeObjects: Boolean, depth: Int): BsonArray =
    BsonArray().also { arr ->
        for (item in items) arr.add(item.toBsonValue(serializeObjects, depth + 1))
    }

// Past the depth limit a container is stored as its string form instead of being walked further
private inline fun Any.nested(depth: Int, convert: () -> BsonValue): BsonValue =
    if (depth >= MAX_NESTING_DEPTH) BsonString(runCatching { toString() }.getOrDefault("<unprintable>"))
    else convert()

private val propertyCache = ConcurrentHashMap<KClass<*>, List<KProperty1<Any, *>>>()
private val LONG_MAX_BI: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)

fun String?.sanitizeElementName(): String {
    if (this == null) return "[NULL]"
    val hasDot = indexOf('.') >= 0
    val hasDollar = indexOf('$') >= 0
    if (!hasDot && !hasDollar) return this
    var s = this
    if (hasDot) s = s.replace('.', '-')
    if (hasDollar) s = s.replace('$', '_')
    return s
}

fun BsonDocument.sanitizeDocumentRecursive(): BsonDocument {
    val sanitizedElements = this.map { e ->
        BsonElement(
            e.key.sanitizeElementName(),
            if (e.value.isDocument) e.value.asDocument().sanitizeDocumentRecursive() else e.value
        )
    }
    return BsonDocument(sanitizedElements)
}

/**
 * Converts a logged value to BSON. Objects without a dedicated mapping are stored as toString(), unless
 * [serializeObjects] is set, in which case their public properties are stored field by field.
 */
fun Any?.toBsonValue(serializeObjects: Boolean = false, depth: Int = 0): BsonValue =
    when (this) {
        null -> BsonNull.VALUE

        // Already BSON
        is BsonValue -> this

        // Maps and collections
        is Map<*, *> -> nested(depth) {
            BsonDocument().also { doc ->
                for ((k, v) in this) {
                    doc.append(k.toString().sanitizeElementName(), v.toBsonValue(serializeObjects, depth + 1))
                }
            }
        }

        is Collection<*> -> nested(depth) { toBsonArray(this, serializeObjects, depth) }
        is Array<*> -> nested(depth) { toBsonArray(this, serializeObjects, depth) }

        // Primitive arrays and binary
        is ByteArray -> BsonBinary(this)
        is IntArray -> BsonArray().also { a -> for (x in this) a.add(BsonInt32(x)) }
        is LongArray -> BsonArray().also { a -> for (x in this) a.add(BsonInt64(x)) }
        is DoubleArray -> BsonArray().also { a -> for (x in this) a.add(BsonDouble(x)) }
        is FloatArray -> BsonArray().also { a -> for (x in this) a.add(BsonDouble(x.toDouble())) }
        is ShortArray -> BsonArray().also { a -> for (x in this) a.add(BsonInt32(x.toInt())) }
        is BooleanArray -> BsonArray().also { a -> for (x in this) a.add(BsonBoolean(x)) }
        is CharArray -> BsonArray().also { a -> for (x in this) a.add(BsonString(x.toString())) }

        // Scalars
        is String -> BsonString(this)
        is Boolean -> BsonBoolean(this)
        is Int -> BsonInt32(this)
        is Short -> BsonInt32(this.toInt())
        is Long -> BsonInt64(this)
        is Float -> BsonDouble(this.toDouble())
        is Double -> BsonDouble(this)

        // Unsigned scalars
        is UByte -> BsonInt32(this.toInt())
        is UShort -> BsonInt32(this.toInt())
        is UInt -> BsonInt64(this.toLong())
        is ULong -> run {
            val bi = BigInteger(this.toString()) // exact unsigned value
            if (bi <= LONG_MAX_BI) BsonInt64(bi.toLong())
            else BsonDecimal128(Decimal128(BigDecimal(bi)))
        }

        // High-fidelity numerics
        is BigDecimal -> BsonDecimal128(Decimal128(this))
        is BigInteger -> BsonDecimal128(Decimal128(BigDecimal(this)))

        // kotlinx.datetime types (UTC semantics for instants)
        is Instant -> BsonDateTime(this.toEpochMilliseconds())
        is LocalDateTime -> BsonDateTime(this.toInstant(TimeZone.UTC).toEpochMilliseconds())
        is LocalDate -> BsonString(this.toString())
        is LocalTime -> BsonString(this.toString())
        is DatePeriod -> BsonDocument().also { d ->
            d.append("years", BsonInt32(this.years))
            d.append("months", BsonInt32(this.months))
            d.append("days", BsonInt32(this.days))
        }

        is DateTimePeriod -> BsonDocument().also { d ->
            d.append("years", BsonInt32(this.years))
            d.append("months", BsonInt32(this.months))
            d.append("days", BsonInt32(this.days))
            d.append("hours", BsonInt32(this.hours))
            d.append("minutes", BsonInt32(this.minutes))
            d.append("seconds", BsonInt32(this.seconds))
            d.append("nanoseconds", BsonInt32(this.nanoseconds))
        }

        is TimeZone -> BsonString(this.id)

        // IDs and enums (covers org.springframework.http.HttpMethod)
        is UUID -> BsonBinary(this)
        is ObjectId -> BsonObjectId(this)
        is Enum<*> -> BsonString(this.name)

        is Comparable<*> -> BsonString(this.toString()) // Fallback for other comparable types

        // Kotlin data classes and general POJOs: field by field only when opted in
        else -> if (!serializeObjects) BsonString(toString()) else nested(depth) {
            BsonDocument().also { doc ->
                val props = propertyCache.getOrPut(this::class) {
                    this::class.memberProperties
                        .asSequence()
                        .filter { p ->
                            p.visibility == KVisibility.PUBLIC &&
                                    p.getter.visibility == KVisibility.PUBLIC &&
                                    (p.getter.javaMethod?.let { m -> Modifier.isPublic(m.modifiers) } ?: true)
                        }
                        .filterIsInstance<KProperty1<Any, *>>()
                        .toList()
                }

                for (p in props) {
                    val v = try {
                        p.get(this)
                    } catch (_: Throwable) {
                        continue
                    }

                    if (v != null)
                        doc.append(p.name.sanitizeElementName(), v.toBsonValue(serializeObjects, depth + 1))
                }
            }
        }
    }
