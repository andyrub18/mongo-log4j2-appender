package io.github.andyrub18

import com.mongodb.ConnectionString
import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoClientSettings
import com.mongodb.MongoConnectionPoolClearedException
import com.mongodb.MongoException
import com.mongodb.MongoInterruptedException
import com.mongodb.MongoNodeIsRecoveringException
import com.mongodb.MongoNotPrimaryException
import com.mongodb.MongoSocketException
import com.mongodb.MongoTimeoutException
import com.mongodb.WriteConcern
import com.mongodb.bulk.BulkWriteError
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.spi.dns.DnsClient
import io.github.andyrub18.helpers.BsonMapping
import io.github.andyrub18.helpers.DropOldestQueue
import io.github.andyrub18.helpers.ThrottledReport
import io.github.andyrub18.helpers.createCollectionIfMissing
import io.github.andyrub18.helpers.ensureLogIndexes
import io.github.andyrub18.mongo.BATCH_SIZE
import io.github.andyrub18.mongo.DEFAULT_COLLECTION_NAME
import io.github.andyrub18.mongo.EXCLUDE_FIELDS
import io.github.andyrub18.mongo.FLUSH_INTERVAL_MS
import io.github.andyrub18.mongo.INCLUDE_LOCATION
import io.github.andyrub18.mongo.INDEXED_FIELDS
import io.github.andyrub18.mongo.LogEntry
import io.github.andyrub18.mongo.MAX_QUEUE_SIZE
import io.github.andyrub18.mongo.ROLLING_INTERVAL
import io.github.andyrub18.mongo.RollingInterval
import io.github.andyrub18.mongo.SERIALIZE_OBJECTS
import io.github.andyrub18.mongo.SHUTDOWN_TIMEOUT_MS
import io.github.andyrub18.mongo.TIME_ZONE
import io.github.andyrub18.mongo.WRITE_CONCERN
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.Appender
import org.apache.logging.log4j.core.Core
import org.apache.logging.log4j.core.Filter
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.plugins.Plugin
import org.apache.logging.log4j.core.config.plugins.PluginBuilderAttribute
import org.apache.logging.log4j.core.config.plugins.PluginBuilderFactory
import org.apache.logging.log4j.core.config.plugins.PluginElement
import org.apache.logging.log4j.core.config.plugins.validation.constraints.Required
import org.apache.logging.log4j.status.StatusLogger
import org.bson.BsonDocument
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.HashSet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import kotlin.math.max
import kotlin.random.Random
import org.apache.logging.log4j.core.util.Builder as Log4jBuilder

@Plugin(
    name = "MongoDbAppender",
    category = Core.CATEGORY_NAME,
    elementType = Appender.ELEMENT_TYPE
)
public class MongoDbAppender internal constructor(
    name: String,
    filter: Filter?,
    private val connectionString: String,
    private val databaseName: String,
    internal val baseCollectionName: String,
    internal val rollingInterval: RollingInterval,
    internal val batchSize: Int,
    internal val flushIntervalMs: Long,
    internal val maxQueueSize: Int,
    internal val writeConcernStr: String?,
    internal val shutdownTimeoutMs: Long = SHUTDOWN_TIMEOUT_MS,
    internal val timeZone: ZoneId = ZoneOffset.UTC,
    internal val serializeObjects: Boolean = SERIALIZE_OBJECTS,
    internal val excludeFields: List<String> = emptyList(),
    internal val includeLocation: Boolean = INCLUDE_LOCATION,
    internal val indexedFields: List<String> = emptyList()
) : AbstractAppender(name, filter, null, true, emptyArray()) {
    private lateinit var client: MongoClient
    private lateinit var database: MongoDatabase
    private lateinit var queue: DropOldestQueue<LogEntry>
    private lateinit var indexBuilders: ExecutorService
    private var worker: Thread? = null

    // Set when stop() gives up waiting: whatever the worker is doing is cut short and counted as dropped
    @Volatile
    private var aborting = false

    private val dropped = AtomicLong(0)

    // Evicted by queue overflow, also counted in dropped. The worker reports it while it happens, through
    // overflowReport, so the logging threads only count. A LongAdder: in overload every append() evicts, and
    // its striped cells keep those threads from contending on one more counter.
    private val evicted = LongAdder()
    private val overflowReport = ThrottledReport(OVERFLOW_REPORT_INTERVAL) { count ->
        statusLogger.error(
            "MongoDbAppender {} dropped {} events, oldest first, because its queue was full (maxQueueSize {}): " +
                "events arrive faster than they are written. Reported at most once a minute",
            name, count, maxQueueSize
        )
    }
    private val notRunningReported = AtomicBoolean(false)
    private val preparedCollections = HashSet<String>() // touched only by the worker
    private val mapping = BsonMapping(serializeObjects, excludeFields)

    /**
     * Events that never reached MongoDB: queue overflow, documents the server rejected, inserts that failed
     * every retry, a shutdown timeout, or the appender having failed to start.
     */
    public val droppedEventCount: Long get() = dropped.get()

    override fun start() {
        try {
            val settings = MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(connectionString))
                .build()

            client = MongoClients.create(settings)
            database = client
                .getDatabase(databaseName)
                .withWriteConcern(writeConcernStr?.let(::writeConcernNamed) ?: WriteConcern.W1)

            // Index builds are rare (one per new collection): a daemon thread runs each and exits after a minute
            // idle. Not virtual threads: their socket I/O makes the JDK start scheduler and poller threads that
            // then stay for the life of the JVM.
            indexBuilders = Executors.newCachedThreadPool(
                Thread.ofPlatform().daemon().name("MongoDbAppender-$name-indexes-", 0).factory()
            )
            // Evicted on overflow: never reaches MongoDB
            queue = DropOldestQueue(maxQueueSize) {
                evicted.increment()
                dropped.incrementAndGet()
            }
            // One thread writes everything, so batches go out in order and the worker's state needs no locks.
            // A daemon, so it never keeps the JVM alive on its own.
            worker = Thread.ofPlatform().daemon().name("MongoDbAppender-$name").start { runWorker() }
        } catch (t: Throwable) {
            // append() counts every event as dropped from here on: the queue either doesn't exist or is closed
            statusLogger.error("MongoDbAppender {} failed to start", name, t)
            if (this::queue.isInitialized) queue.close()
            if (this::client.isInitialized) runCatching { client.close() }
        }
        super.start()
    }

    override fun append(event: LogEvent?) {
        if (event == null) return
        // Ignored, not dropped: see isDriverChatter
        if (event.isDriverChatter()) return
        if (!this::queue.isInitialized) {
            // start() failed: no worker will ever write this event
            dropped.incrementAndGet()
            if (notRunningReported.compareAndSet(false, true)) {
                statusLogger.error(
                    "MongoDbAppender {} is not running because it failed to start; dropping log events",
                    name
                )
            }
            return
        }

        val entry = try {
            LogEntry.fromLogEvent(event, mapping, includeLocation)
        } catch (t: Throwable) {
            statusLogger.error("MongoDbAppender {} could not map an event; dropping it", name, t)
            dropped.incrementAndGet()
            return
        }

        // Never waits. Fails only once the queue is closed (stopping); overflow is counted by the queue itself
        if (!queue.offer(entry)) dropped.incrementAndGet()
    }

    // Log4j stops appenders through stop(timeout, unit); the no-arg stop() delegates here with a timeout of 0.
    override fun stop(timeout: Long, timeUnit: TimeUnit): Boolean {
        setStopping()
        super.stop(timeout, timeUnit, false)
        val waitMs = if (timeout > 0) timeUnit.toMillis(timeout) else shutdownTimeoutMs
        try {
            // The worker writes what's left, then ends; events appended from now on are refused and counted
            if (this::queue.isInitialized) queue.close()
            worker?.let { thread ->
                if (waitMs > 0) thread.join(Duration.ofMillis(waitMs))
                if (thread.isAlive) {
                    statusLogger.error(
                        "MongoDbAppender {} did not drain within {} ms; discarding pending events",
                        name,
                        waitMs
                    )
                    aborting = true
                    thread.interrupt()
                    thread.join(Duration.ofSeconds(1))
                }
            }
            // After an abort, whatever is still queued never reaches MongoDB
            if (this::queue.isInitialized) dropped.addAndGet(queue.clear().toLong())
            val lost = dropped.get()
            if (lost > 0) {
                statusLogger.error("MongoDbAppender {} dropped {} log events in total", name, lost)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            statusLogger.error("MongoDbAppender {} interrupted while stopping; pending events may be lost", name)
        } catch (t: Throwable) {
            statusLogger.error("MongoDbAppender {} failed to stop cleanly", name, t)
        } finally {
            if (this::indexBuilders.isInitialized) indexBuilders.shutdownNow()
            // Also unblocks a worker still stuck in a socket read: interrupts don't reach blocking socket I/O
            try {
                if (this::client.isInitialized) client.close()
            } catch (_: Throwable) {
            }
        }
        setStopped()
        return true
    }

    /** Once per collection: create it if needed, then build its indexes in the background. */
    private fun prepareCollection(name: String) {
        if (!preparedCollections.add(name)) return
        // Created here, before its indexes and its first insert, so those two never race to create it implicitly
        try {
            database.createCollectionIfMissing(name)
        } catch (t: Throwable) {
            if (aborting || t.isInterruption()) throw InterruptedException("stop() gave up waiting")
            statusLogger.warn("MongoDbAppender {} could not create collection {} (continuing)", this.name, name, t)
        }
        // Not awaited: indexing an existing large collection (e.g. the current month's, on first upgrade) can take
        // minutes, and the worker must keep draining the queue meanwhile. On a new collection it is instant.
        try {
            indexBuilders.execute { buildIndexes(name) }
        } catch (_: RejectedExecutionException) {
            // stop() has shut the builders down
        }
    }

    /**
     * Builds [collection]'s indexes, retrying transient failures until they succeed or the appender stops.
     * A collection first used while MongoDB is unreachable would otherwise go without indexes until the next
     * period, or the next restart. The wait between attempts doubles from 1 s up to 1 min, so a long outage
     * costs one attempt a minute; inserts are retried separately, by [flushBatchResilient].
     */
    private fun buildIndexes(collection: String) {
        var attempts = 0
        var waitMs = INDEX_RETRY_FIRST_WAIT_MS
        while (true) {
            attempts++
            try {
                database.ensureLogIndexes(collection, indexedFields)
                if (attempts > 1) {
                    statusLogger.info(
                        "MongoDbAppender {} created indexes on {} after {} attempts", name, collection, attempts
                    )
                }
                return
            } catch (t: Throwable) {
                if (t.isInterruption() || isStopping || isStopped) return // the appender is stopping
                if (!t.isTransient()) {
                    // Missing permissions, an invalid indexedFields entry, ...: another attempt would fail the same way
                    statusLogger.warn("MongoDbAppender {} could not create indexes on {}", name, collection, t)
                    return
                }
                // Reported once: an outage would otherwise repeat it every minute
                if (attempts == 1) {
                    statusLogger.warn(
                        "MongoDbAppender {} could not create indexes on {} yet; retrying in the background",
                        name, collection, t
                    )
                }
                try {
                    Thread.sleep(Duration.ofMillis(waitMs))
                } catch (_: InterruptedException) {
                    return
                }
                waitMs = (waitMs * 2).coerceAtMost(INDEX_RETRY_MAX_WAIT_MS)
            }
        }
    }

    /**
     * The worker thread: takes events off the queue in batches and writes a batch when it holds [batchSize]
     * events or [flushIntervalMs] has passed. Once stop() closes the queue, it writes what's left and ends.
     */
    private fun runWorker() {
        val batch = ArrayList<LogEntry>(batchSize)
        try {
            // Ready the current period's collection before the first event needs it
            prepareCollection(RollingInterval.getCollectionName(baseCollectionName, rollingInterval, timeZone))

            val flushIntervalNs = TimeUnit.MILLISECONDS.toNanos(flushIntervalMs)
            var nextFlushDeadline = System.nanoTime() + flushIntervalNs
            while (true) {
                queue.drainTo(batch, batchSize - batch.size, nextFlushDeadline - System.nanoTime())
                val drained = queue.isDrained
                val now = System.nanoTime()
                overflowReport.update(evicted.sum(), now)
                // Once stopping, write whatever is left instead of waiting for the next deadline
                if (drained || batch.size >= batchSize || now - nextFlushDeadline >= 0) {
                    if (batch.isNotEmpty()) writeBatch(batch)
                    nextFlushDeadline = now + flushIntervalNs
                }
                if (drained && batch.isEmpty()) return
            }
        } catch (_: InterruptedException) {
            // stop() gave up waiting: the events in hand never reached MongoDB (writeBatch counts its own)
            dropped.addAndGet(batch.size.toLong())
        } catch (t: Throwable) {
            dropped.addAndGet(batch.size.toLong())
            statusLogger.error("MongoDbAppender {} worker failed; dropping {} events", name, batch.size, t)
        } finally {
            // Overflow since the last report, so stop()'s total that follows is explained
            overflowReport.flush(evicted.sum(), System.nanoTime())
        }
    }

    /**
     * Writes [batch], then empties it. Each event goes to the collection of the period it was logged in (its
     * utcTimestamp in [timeZone]), not the period current at write time: a batch written just after
     * midnight, or after an outage, holds events from earlier periods.
     */
    private fun writeBatch(batch: ArrayList<LogEntry>) {
        var unwritten = batch.size
        try {
            val byCollection = LinkedHashMap<String, MutableList<LogEntry>>()
            for (entry in batch) byCollection.getOrPut(collectionNameFor(entry)) { ArrayList() }.add(entry)
            for ((collection, entries) in byCollection) {
                prepareCollection(collection)
                flushBatchResilient(database.getCollection(collection, BsonDocument::class.java), entries)
                unwritten -= entries.size
            }
        } catch (e: InterruptedException) {
            // stop() gave up waiting: the collections not yet written to never got their events
            dropped.addAndGet(unwritten.toLong())
            throw e
        } catch (t: Throwable) {
            dropped.addAndGet(unwritten.toLong())
            statusLogger.error("MongoDbAppender {} could not write {} events; dropping them", name, unwritten, t)
        } finally {
            batch.clear()
        }
    }

    // collectionNameFor's last answer. Events logged in the same second always share a collection, and only
    // the worker calls it, so a single remembered second saves formatting a date for nearly every event.
    private var namedSecond = Long.MIN_VALUE
    private var namedCollection = ""

    private fun collectionNameFor(entry: LogEntry): String {
        val millis = entry.utcTimestamp.value
        val second = Math.floorDiv(millis, 1_000L)
        if (second != namedSecond) {
            namedCollection = RollingInterval.getCollectionName(
                baseCollectionName, rollingInterval, timeZone, Instant.ofEpochMilli(millis)
            )
            namedSecond = second
        }
        return namedCollection
    }

    /**
     * Inserts [batch], retrying only transient failures (see [isTransient]); any other error would fail the
     * same way on every attempt, so the batch is dropped at once.
     * Re-sending is safe: entries carry their own _id, so a document an earlier attempt already stored
     * comes back as a duplicate-key error and counts as written.
     * Throws InterruptedException when stop() gives up waiting; the caller counts the batch as dropped.
     */
    internal fun flushBatchResilient(col: MongoCollection<BsonDocument>, batch: List<LogEntry>) {
        if (batch.isEmpty()) return
        val documents = batch.map { it.toDocument() }
        var attempt = 0
        var delayMs = 100L
        while (true) {
            try {
                col.insertMany(documents, InsertManyOptions().ordered(false))
                return
            } catch (e: MongoBulkWriteException) {
                // The server answered for every document: those without a write error are stored, and a
                // per-document error (validation, size, ...) would fail the same way on every retry
                val rejected = e.writeErrors.filterNot { it.isDuplicateId() }
                if (rejected.isNotEmpty()) {
                    dropped.addAndGet(rejected.size.toLong())
                    statusLogger.error(
                        "MongoDbAppender {}: server rejected {} of {} events (not retried). First error: {}",
                        name, rejected.size, batch.size, rejected.first().message
                    )
                }
                e.writeConcernError?.let {
                    statusLogger.warn(
                        "MongoDbAppender {}: events stored but write concern not satisfied: {}",
                        name,
                        it.message
                    )
                }
                return
            } catch (t: Throwable) {
                if (aborting || t.isInterruption()) throw InterruptedException("stop() gave up waiting")
                attempt++
                val transient = t.isTransient()
                if (!transient || attempt >= 5) {
                    dropped.addAndGet(batch.size.toLong())
                    val reason =
                        if (transient) "failed after $attempt attempts" else "failed with a non-retryable error"
                    statusLogger.error("MongoDbAppender {} insert {}; dropping {} events", name, reason, batch.size, t)
                    return
                }
                val jitter = (delayMs * 0.2 * Random.nextDouble()).toLong()
                val sleep = (delayMs + jitter).coerceAtMost(5_000L)
                statusLogger.warn("MongoDbAppender {} insert retry #{} in {} ms: {}", name, attempt, sleep, t.message)
                Thread.sleep(Duration.ofMillis(sleep))
                delayMs = (delayMs * 2).coerceAtMost(5_000L)
            }
        }
    }

    /**
     * An event from the MongoDB driver's own loggers below WARN. At DEBUG the driver logs every command it
     * sends, including this appender's inserts: if SLF4J is routed into Log4j and such events reached
     * MongoDB, each write would produce more events to write. Warnings and errors are rare, can't feed a
     * loop, and may be the application's own driver reporting a real problem, so they are stored.
     */
    private fun LogEvent.isDriverChatter(): Boolean {
        val logger = loggerName ?: return false
        val fromDriver = logger.startsWith(DRIVER_LOGGER_PREFIX) || logger == DRIVER_LOGGER
        return fromDriver && !level.isMoreSpecificThan(Level.WARN)
    }

    private fun BulkWriteError.isDuplicateId() =
        ErrorCategory.fromErrorCode(code) == ErrorCategory.DUPLICATE_KEY && message.contains("_id_")

    /**
     * Failures that the same request can get past later: the network, MongoDB being unreachable, a replica
     * set election, or an error the server or driver labels retryable. Anything else (a rejected command such
     * as BadValue, a document the driver cannot encode, ...) fails the same way every time.
     */
    private fun Throwable.isTransient(): Boolean = when (this) {
        is MongoSocketException, is MongoTimeoutException, is MongoConnectionPoolClearedException,
        is MongoNotPrimaryException, is MongoNodeIsRecoveringException -> true
        // Written as strings: "RetryableWriteError" has no public constant, and the other two only exist from
        // driver 5.12, while applications may pin an older driver (Spring Boot's dependency management, for one)
        is MongoException -> hasErrorLabel("RetryableWriteError") ||
                hasErrorLabel("RetryableError") ||
                hasErrorLabel("SystemOverloadedError")

        else -> false
    }

    /**
     * stop() interrupting this thread, wherever the interrupt landed: in a wait (InterruptedException) or in
     * the driver, which reports it as MongoInterruptedException.
     */
    private fun Throwable.isInterruption(): Boolean = this is InterruptedException || this is MongoInterruptedException

    /**
     * Log4j injects only the attributes present in the configuration and leaves the other fields alone,
     * so the initializers below are the real defaults (a @PluginFactory with Kotlin default arguments
     * receives 0/null for missing attributes instead).
     */
    public class Builder : Log4jBuilder<MongoDbAppender> {
        @field:PluginBuilderAttribute
        @field:Required(message = "No name provided for MongoDbAppender")
        @JvmField
        public var name: String? = null

        @field:PluginBuilderAttribute(sensitive = true)
        @field:Required(message = "No connectionString provided for MongoDbAppender")
        @JvmField
        public var connectionString: String? = null

        @field:PluginBuilderAttribute
        @field:Required(message = "No database provided for MongoDbAppender")
        @JvmField
        public var database: String? = null

        @field:PluginBuilderAttribute
        @JvmField
        public var collection: String = DEFAULT_COLLECTION_NAME

        @field:PluginBuilderAttribute
        @JvmField
        public var rollingInterval: String = ROLLING_INTERVAL

        @field:PluginBuilderAttribute
        @JvmField
        public var batchSize: Int = BATCH_SIZE

        @field:PluginBuilderAttribute
        @JvmField
        public var flushIntervalMs: Long = FLUSH_INTERVAL_MS

        @field:PluginBuilderAttribute
        @JvmField
        public var maxQueueSize: Int = MAX_QUEUE_SIZE

        @field:PluginBuilderAttribute
        @JvmField
        public var writeConcern: String = WRITE_CONCERN

        @field:PluginBuilderAttribute
        @JvmField
        public var shutdownTimeoutMs: Long = SHUTDOWN_TIMEOUT_MS

        /** IANA zone id (e.g. America/Port-au-Prince) used to name rolled collections. */
        @field:PluginBuilderAttribute
        @JvmField
        public var timeZone: String = TIME_ZONE

        /**
         * When true (default), logged objects are stored as nested documents of their public properties, so
         * they can be queried. When false they are stored as toString().
         */
        @field:PluginBuilderAttribute
        @JvmField
        public var serializeObjects: Boolean = SERIALIZE_OBJECTS

        /**
         * Comma-separated field names left out of stored documents at any depth, e.g. "password,*token,*secret*".
         * Case-insensitive; `*` matches any characters.
         */
        @field:PluginBuilderAttribute
        @JvmField
        public var excludeFields: String = EXCLUDE_FIELDS

        /**
         * Store the caller's class, method, file and line under `source`. Off by default: loggerName already
         * holds the class for per-class loggers, and for synchronous loggers Log4j finds the location by
         * walking the stack on the logging thread for every event.
         */
        @field:PluginBuilderAttribute
        @JvmField
        public var includeLocation: Boolean = INCLUDE_LOCATION

        /**
         * Comma-separated fields to index, e.g. "level,loggerName,properties.args.customer.name". Each gets a
         * (field, utcTimestamp) index; utcTimestamp alone is always indexed. Every index slows inserts a little.
         */
        @field:PluginBuilderAttribute
        @JvmField
        public var indexedFields: String = INDEXED_FIELDS

        @field:PluginElement("Filter")
        @JvmField
        public var filter: Filter? = null

        // Log4j's annotation processor requires a public setX returning the builder for every attribute;
        // @JvmField above keeps Kotlin from generating a conflicting void setX.
        public fun setName(value: String?): Builder = apply { name = value }
        public fun setConnectionString(value: String?): Builder = apply { connectionString = value }
        public fun setDatabase(value: String?): Builder = apply { database = value }
        public fun setCollection(value: String): Builder = apply { collection = value }
        public fun setRollingInterval(value: String): Builder = apply { rollingInterval = value }
        public fun setBatchSize(value: Int): Builder = apply { batchSize = value }
        public fun setFlushIntervalMs(value: Long): Builder = apply { flushIntervalMs = value }
        public fun setMaxQueueSize(value: Int): Builder = apply { maxQueueSize = value }
        public fun setWriteConcern(value: String): Builder = apply { writeConcern = value }
        public fun setShutdownTimeoutMs(value: Long): Builder = apply { shutdownTimeoutMs = value }
        public fun setTimeZone(value: String): Builder = apply { timeZone = value }
        public fun setSerializeObjects(value: Boolean): Builder = apply { serializeObjects = value }
        public fun setExcludeFields(value: String): Builder = apply { excludeFields = value }
        public fun setIncludeLocation(value: Boolean): Builder = apply { includeLocation = value }
        public fun setIndexedFields(value: String): Builder = apply { indexedFields = value }
        public fun setFilter(value: Filter?): Builder = apply { filter = value }

        override fun build(): MongoDbAppender? {
            val name = name
            val connectionString = connectionString
            val database = database
            if (name.isNullOrBlank() || connectionString.isNullOrBlank() || database.isNullOrBlank()) return null
            // Rejected here, like a missing attribute, rather than in start(): an appender that can never connect
            // would only drop events. The driver's message names the problem; the string itself may hold a password.
            // Syntax only: OFFLINE_DNS keeps a mongodb+srv:// string from triggering a DNS lookup here.
            try {
                ConnectionString(connectionString, OFFLINE_DNS)
            } catch (e: IllegalArgumentException) {
                statusLogger.error("MongoDbAppender {}: invalid connectionString: {}", name, e.message)
                return null
            }
            // Like timeZone below, a typo is reported and falls back to the default instead of losing the appender
            val interval =
                RollingInterval.entries.firstOrNull { it.name.equals(rollingInterval.trim(), ignoreCase = true) }
                    ?: RollingInterval.Day.also {
                        statusLogger.error(
                            "MongoDbAppender {}: unknown rollingInterval '{}', using Day",
                            name,
                            rollingInterval
                        )
                    }
            if (interval == RollingInterval.Minute) {
                statusLogger.warn(
                    "MongoDbAppender {}: rollingInterval Minute creates 1,440 collections a day, " +
                        "each with its own indexes",
                    name
                )
            }
            if (writeConcernNamed(writeConcern) == null) {
                statusLogger.error("MongoDbAppender {}: unknown writeConcern '{}', using W1", name, writeConcern)
            }
            val zone = runCatching { ZoneId.of(timeZone) }.getOrElse {
                // Keep logging (in UTC-named collections) rather than losing the appender over a typo
                statusLogger.error("MongoDbAppender {}: unknown timeZone '{}', using UTC", name, timeZone)
                ZoneOffset.UTC
            }
            return MongoDbAppender(
                name = name,
                filter = filter,
                connectionString = connectionString,
                databaseName = database,
                baseCollectionName = collection,
                rollingInterval = interval,
                batchSize = max(1, batchSize),
                flushIntervalMs = max(1, flushIntervalMs),
                maxQueueSize = max(256, maxQueueSize),
                writeConcernStr = writeConcern,
                shutdownTimeoutMs = max(0, shutdownTimeoutMs),
                timeZone = zone,
                serializeObjects = serializeObjects,
                excludeFields = excludeFields.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                includeLocation = includeLocation,
                indexedFields = indexedFields.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            )
        }
    }

    public companion object {
        // Log4j's own diagnostics channel: shown according to <Configuration status="...">, where ERROR is the
        // default. Lost events are logged at ERROR, problems the appender works around at WARN.
        private val statusLogger = StatusLogger.getLogger()

        // Answers every DNS query with no records. Parsing a mongodb+srv:// string otherwise looks up its TXT
        // record, which would put network I/O, and its failures, into reading the configuration.
        private val OFFLINE_DNS = DnsClient { _, _ -> emptyList() }

        /** The write concern a writeConcern attribute names, in any letter case, or null if it names none. */
        private fun writeConcernNamed(value: String): WriteConcern? = when (value.trim().uppercase()) {
            "ACKNOWLEDGED", "W1" -> WriteConcern.W1
            "W2" -> WriteConcern.W2
            "W3" -> WriteConcern.W3
            "MAJORITY" -> WriteConcern.MAJORITY
            "UNACKNOWLEDGED", "W0" -> WriteConcern.UNACKNOWLEDGED
            else -> null
        }

        // How often ongoing queue overflow is reported: often enough to notice, without flooding the status log
        private val OVERFLOW_REPORT_INTERVAL = Duration.ofMinutes(1)

        // The wait between attempts to build a collection's indexes while MongoDB is unreachable: doubles up to the max
        private const val INDEX_RETRY_FIRST_WAIT_MS = 1_000L
        private const val INDEX_RETRY_MAX_WAIT_MS = 60_000L

        // The MongoDB driver's loggers: org.mongodb.driver.cluster, .connection, .protocol.command, ...
        private const val DRIVER_LOGGER = "org.mongodb.driver"
        private const val DRIVER_LOGGER_PREFIX = "$DRIVER_LOGGER."

        @PluginBuilderFactory
        @JvmStatic
        public fun newBuilder(): Builder = Builder()
    }
}
