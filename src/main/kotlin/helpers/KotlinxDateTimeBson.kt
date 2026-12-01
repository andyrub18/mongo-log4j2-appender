package io.github.andyrub18.helpers

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DateTimePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.bson.BsonDateTime
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.BsonValue

/**
 * BSON for kotlinx-datetime values, stored like their java.time counterparts (see `toBsonValue`).
 *
 * kotlinx-datetime is not a dependency of the appender (it is `compileOnly`): only an application that has
 * the library can log its values. So nothing touches this object unless the library was found on the class
 * path, and an application without it never needs its classes.
 */
internal object KotlinxDateTimeBson {
    /** The BSON for [value] if it's a kotlinx-datetime value, else null. */
    fun toBson(value: Any): BsonValue? = when (value) {
        is LocalDateTime -> BsonDateTime(value.toInstant(TimeZone.UTC).toEpochMilliseconds())
        is LocalDate -> BsonString(value.toString())
        is LocalTime -> BsonString(value.toString())
        is DatePeriod -> BsonDocument().also { d ->
            d.append("years", BsonInt32(value.years))
            d.append("months", BsonInt32(value.months))
            d.append("days", BsonInt32(value.days))
        }

        is DateTimePeriod -> BsonDocument().also { d ->
            d.append("years", BsonInt32(value.years))
            d.append("months", BsonInt32(value.months))
            d.append("days", BsonInt32(value.days))
            d.append("hours", BsonInt32(value.hours))
            d.append("minutes", BsonInt32(value.minutes))
            d.append("seconds", BsonInt32(value.seconds))
            d.append("nanoseconds", BsonInt32(value.nanoseconds))
        }

        is TimeZone -> BsonString(value.id)
        else -> null
    }
}
