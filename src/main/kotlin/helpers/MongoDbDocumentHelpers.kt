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

private val documentCache = ThreadLocal.withInitial { BsonDocument() }
private val arrayCache = ThreadLocal.withInitial { BsonArray() }

private val conversionDepth = ThreadLocal.withInitial { 0 }
private inline fun <reified T> withDepth(block: (prevDepth: Int) -> T): T {
    val prev = conversionDepth.get()
    conversionDepth.set(prev + 1)
    try {
        return block(prev)
    } finally {
        conversionDepth.set(prev)
    }
}

private inline fun buildBsonDocument(populate: (BsonDocument) -> Unit): BsonDocument =
    withDepth { prev ->
        if (prev == 0) {
            val doc = documentCache.get()
            doc.clear()
            populate(doc)
            doc.clone()
        } else {
            val doc = BsonDocument()
            populate(doc)
            doc
        }
    }

private inline fun buildBsonArray(populate: (BsonArray) -> Unit): BsonArray =
    withDepth { prev ->
        if (prev == 0) {
            val arr = arrayCache.get()
            arr.clear()
            populate(arr)
            arr.clone()
        } else {
            val arr = BsonArray()
            populate(arr)
            arr
        }
    }

private fun toBsonArray(items: Iterable<*>): BsonArray =
    buildBsonArray { arr ->
        for (item in items) arr.add(item.toBsonValue())
    }

private fun toBsonArray(items: Array<*>): BsonArray =
    buildBsonArray { arr ->
        for (item in items) arr.add(item.toBsonValue())
    }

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

fun Any?.toBsonValue(): BsonValue =
    when (this) {
        null -> BsonNull.VALUE

        // Already BSON
        is BsonValue -> this

        // Maps and collections
        is Map<*, *> -> buildBsonDocument { doc ->
            for ((k, v) in this) {
                doc.append(k.toString().sanitizeElementName(), v.toBsonValue())
            }
        }

        is Collection<*> -> toBsonArray(this)
        is Array<*> -> toBsonArray(this)

        // Primitive arrays and binary (no shared cache to stay re-entrant-safe)
        is ByteArray -> BsonBinary(this)
        is IntArray -> buildBsonArray { a -> for (x in this) a.add(BsonInt32(x)) }
        is LongArray -> buildBsonArray { a -> for (x in this) a.add(BsonInt64(x)) }
        is DoubleArray -> buildBsonArray { a -> for (x in this) a.add(BsonDouble(x)) }
        is FloatArray -> buildBsonArray { a -> for (x in this) a.add(BsonDouble(x.toDouble())) }
        is ShortArray -> buildBsonArray { a -> for (x in this) a.add(BsonInt32(x.toInt())) }
        is BooleanArray -> buildBsonArray { a -> for (x in this) a.add(BsonBoolean(x)) }
        is CharArray -> buildBsonArray { a -> for (x in this) a.add(BsonString(x.toString())) }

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
        is DatePeriod -> buildBsonDocument { d ->
            d.append("years", BsonInt32(this.years))
            d.append("months", BsonInt32(this.months))
            d.append("days", BsonInt32(this.days))
        }

        is DateTimePeriod -> buildBsonDocument { d ->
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

        // Kotlin data classes and general POJOs
        else -> buildBsonDocument { doc ->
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
                    doc.append(p.name.sanitizeElementName(), v.toBsonValue())
            }
        }
    }
