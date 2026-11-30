package io.github.andyrub18.helpers

import io.github.andyrub18.mongo.SERIALIZE_OBJECTS
import kotlinx.datetime.*
import kotlinx.datetime.TimeZone
import org.bson.*
import org.bson.types.Decimal128
import org.bson.types.ObjectId
import java.math.BigDecimal
import java.math.BigInteger
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.DoubleAdder
import java.util.concurrent.atomic.LongAdder
import kotlin.collections.iterator
import kotlin.time.Instant

/** Nesting levels converted before falling back to toString(); bounds cycles and very large object graphs. */
internal const val MAX_NESTING_DEPTH = 8

/**
 * How logged values become BSON; built once per appender.
 *
 * @param serializeObjects store objects without a dedicated mapping field by field (true) or as toString()
 * @param excludeFields field names left out of every stored document, at any depth. Case-insensitive;
 *   `*` matches any characters, so `*token` also drops `apiToken` and `sessionToken`.
 */
internal class BsonMapping(
    val serializeObjects: Boolean = SERIALIZE_OBJECTS,
    excludeFields: Collection<String> = emptyList()
) {
    private val exactNames = excludeFields.filterNot { '*' in it }.map { it.lowercase() }.toHashSet()
    private val patterns = excludeFields.filter { '*' in it }.map { field ->
        Regex(field.split('*').joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
    }
    val hasExclusions = exactNames.isNotEmpty() || patterns.isNotEmpty()

    fun isExcluded(name: String): Boolean =
        hasExclusions && (name.lowercase() in exactNames || patterns.any { it.matches(name) })

    companion object {
        val DEFAULT = BsonMapping()
    }
}

/** Drops excluded fields from BSON that arrives ready-made (a logged BsonDocument, a JSON message). */
internal fun BsonValue.withoutExcludedFields(mapping: BsonMapping): BsonValue = when {
    !mapping.hasExclusions -> this
    isDocument -> BsonDocument().also { out ->
        for ((k, v) in asDocument()) if (!mapping.isExcluded(k)) out.append(k, v.withoutExcludedFields(mapping))
    }
    isArray -> BsonArray(asArray().map { it.withoutExcludedFields(mapping) })
    else -> this
}

private fun toBsonArray(items: Iterable<*>, mapping: BsonMapping, depth: Int): BsonArray =
    BsonArray().also { arr ->
        for (item in items) arr.add(item.toBsonValue(mapping, depth + 1))
    }

private fun toBsonArray(items: Array<*>, mapping: BsonMapping, depth: Int): BsonArray =
    BsonArray().also { arr ->
        for (item in items) arr.add(item.toBsonValue(mapping, depth + 1))
    }

// Past the depth limit a container is stored as its string form instead of being walked further
private inline fun Any.nested(depth: Int, convert: () -> BsonValue): BsonValue =
    if (depth >= MAX_NESTING_DEPTH) BsonString(runCatching { toString() }.getOrDefault("<unprintable>"))
    else convert()

private val LONG_MAX_BI: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)

internal fun String?.sanitizeElementName(): String {
    if (this == null) return "[NULL]"
    val hasDot = indexOf('.') >= 0
    val hasDollar = indexOf('$') >= 0
    if (!hasDot && !hasDollar) return this
    var s = this
    if (hasDot) s = s.replace('.', '-')
    if (hasDollar) s = s.replace('$', '_')
    return s
}

/**
 * Converts a logged value to BSON. Objects without a dedicated mapping are stored field by field (their
 * public properties) unless [BsonMapping.serializeObjects] is off, in which case they are stored as
 * toString(). Fields matching [BsonMapping.isExcluded] are left out at every level.
 */
internal fun Any?.toBsonValue(mapping: BsonMapping = BsonMapping.DEFAULT, depth: Int = 0): BsonValue =
    when (this) {
        null -> BsonNull.VALUE

        // Already BSON
        is BsonValue -> withoutExcludedFields(mapping)

        // Maps and collections
        is Map<*, *> -> nested(depth) {
            BsonDocument().also { doc ->
                for ((k, v) in this) {
                    val key = k.toString()
                    if (mapping.isExcluded(key)) continue
                    doc.append(key.sanitizeElementName(), v.toBsonValue(mapping, depth + 1))
                }
            }
        }

        is Collection<*> -> nested(depth) { toBsonArray(this, mapping, depth) }
        is Array<*> -> nested(depth) { toBsonArray(this, mapping, depth) }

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
        is Byte -> BsonInt32(this.toInt())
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

        // java.time / java.util dates: real BSON dates, so range queries and sorting work. Must precede the
        // Comparable fallback below, which would store them as text. Same rules as the kotlinx types above.
        is java.time.Instant -> BsonDateTime(this.toEpochMilli())
        is java.time.ZonedDateTime -> BsonDateTime(this.toInstant().toEpochMilli())
        is java.time.OffsetDateTime -> BsonDateTime(this.toInstant().toEpochMilli())
        is java.time.LocalDateTime -> BsonDateTime(this.toInstant(java.time.ZoneOffset.UTC).toEpochMilli())
        is java.time.LocalDate -> BsonString(this.toString())
        is java.time.LocalTime -> BsonString(this.toString())
        is Date -> BsonDateTime(this.time) // also java.sql.Date / Timestamp
        is Calendar -> BsonDateTime(this.timeInMillis)

        // IDs and enums (covers org.springframework.http.HttpMethod)
        is UUID -> BsonBinary(this)
        is ObjectId -> BsonObjectId(this)
        is Enum<*> -> BsonString(this.name)

        // An Optional is stored as its value, or null when empty
        is Optional<*> -> orElse(null).toBsonValue(mapping, depth)

        // Atomic holders and adders: their current value, so counters stay numbers
        is AtomicInteger -> BsonInt32(get())
        is AtomicLong -> BsonInt64(get())
        is AtomicBoolean -> BsonBoolean(get())
        is LongAdder -> BsonInt64(sum())
        is DoubleAdder -> BsonDouble(sum())
        is AtomicReference<*> -> nested(depth) { get().toBsonValue(mapping, depth + 1) }

        is Comparable<*> -> BsonString(this.toString()) // Fallback for other comparable types

        else -> when {
            !mapping.serializeObjects -> BsonString(toString())

            // Any other JDK class (URL, Locale, InetSocketAddress, Thread, ...): its text. Its getters are never
            // called, since they can have side effects (URL.getContent() opens a connection). Exceptions and
            // map entries keep their documents, { message, cause } and { key, value }.
            javaClass.isJdkClass() && this !is Throwable && this !is Map.Entry<*, *> ->
                BsonString(runCatching { toString() }.getOrDefault("<unprintable>"))

            // Kotlin and Java objects: property by property (see propertyReaders)
            else -> nested(depth) {
                BsonDocument().also { doc ->
                    for (p in propertyReaders(javaClass)) {
                        // Checked before the getter runs, so an excluded property is never even read
                        if (mapping.isExcluded(p.name)) continue
                        val v = try {
                            p.read(this)
                        } catch (_: Throwable) {
                            continue
                        }

                        if (v != null)
                            doc.append(p.name.sanitizeElementName(), v.toBsonValue(mapping, depth + 1))
                    }
                }
            }
        }
    }
