package io.github.andyrub18

import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * kotlinx-datetime is optional: a Java application usually doesn't have it. These tests load the appender's
 * classes through a class loader that can't see the library, so a code path that still needs it fails here
 * with NoClassDefFoundError, as it would in such an application.
 */
class WithoutKotlinxDateTimeTest {

    /** Loads this library's main classes itself, refuses kotlinx.datetime, and leaves the rest to its parent. */
    private class WithoutKotlinxDateTime : URLClassLoader(
        arrayOf(MongoDbAppender::class.java.protectionDomain.codeSource.location),
        WithoutKotlinxDateTimeTest::class.java.classLoader
    ) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
            if (name.startsWith("kotlinx.datetime.")) throw ClassNotFoundException("hidden for this test: $name")
            val loaded = findLoadedClass(name)
                ?: if (name.startsWith("io.github.andyrub18.")) findClass(name) else super.loadClass(name, false)
            if (resolve) resolveClass(loaded)
            loaded
        }
    }

    private val loader = WithoutKotlinxDateTime()

    /** Calls through reflection and unwraps the error a missing class would raise. */
    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    @Test
    fun `values are converted without kotlinx-datetime`() {
        val mappingClass = loader.loadClass("io.github.andyrub18.helpers.BsonMapping")
        val mapping = mappingClass.getConstructor(Boolean::class.javaPrimitiveType, Collection::class.java)
            .newInstance(true, emptyList<String>())
        val toBsonValue = loader.loadClass("io.github.andyrub18.helpers.MongoDbDocumentHelpersKt")
            .getMethod("toBsonValue", Any::class.java, mappingClass, Int::class.javaPrimitiveType)

        fun convert(value: Any) = call { toBsonValue.invoke(null, value, mapping, 0) }

        assertEquals(BsonString("2026-10-02"), convert(LocalDate.of(2026, 10, 2)))
        assertEquals(BsonDocument("x", BsonInt32(1)).append("y", BsonInt32(2)), convert(JavaPoint(1, 2)))
        assertEquals(BsonString("alice"), (convert(Customer("alice", "pw")) as BsonDocument)["name"])
    }

    @Test
    fun `the appender is built, with its time zone, without kotlinx-datetime`() {
        val appenderClass = loader.loadClass("io.github.andyrub18.MongoDbAppender")
        val builder = call { appenderClass.getMethod("newBuilder").invoke(null) }
        val builderClass = builder.javaClass
        builderClass.getMethod("setName", String::class.java).invoke(builder, "no-kotlinx")
        builderClass.getMethod("setConnectionString", String::class.java).invoke(builder, "mongodb://localhost")
        builderClass.getMethod("setDatabase", String::class.java).invoke(builder, "test")
        builderClass.getMethod("setTimeZone", String::class.java).invoke(builder, "America/Port-au-Prince")

        assertNotNull(call { builderClass.getMethod("build").invoke(builder) })
    }

    @Test
    fun `collections are named without kotlinx-datetime`() {
        val rolling = loader.loadClass("io.github.andyrub18.mongo.RollingInterval")
        val companion = rolling.getField("Companion").get(null)
        val getCollectionName = companion.javaClass.getMethod(
            "getCollectionName", String::class.java, rolling, ZoneId::class.java, Instant::class.java
        )

        val name = call {
            getCollectionName.invoke(
                companion, "logs", rolling.getField("Day").get(null), ZoneId.of("America/Port-au-Prince"),
                Instant.parse("2026-10-03T02:00:00Z")
            )
        }

        assertEquals("logs_20261002", name)
    }
}
