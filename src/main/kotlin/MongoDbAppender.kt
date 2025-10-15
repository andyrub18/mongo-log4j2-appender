package io.github.andyruban

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.WriteConcern
import com.mongodb.client.model.InsertManyOptions
import com.mongodb.kotlin.client.coroutine.MongoClient
import com.mongodb.kotlin.client.coroutine.MongoCollection
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import io.github.andyruban.mongo.BATCH_SIZE
import io.github.andyruban.mongo.DEFAULT_COLLECTION_NAME
import io.github.andyruban.mongo.FLUSH_INTERVAL_MS
import io.github.andyruban.mongo.LogEntry
import io.github.andyruban.mongo.MAX_QUEUE_SIZE
import io.github.andyruban.mongo.ROLLING_INTERVAL
import io.github.andyruban.mongo.RollingInterval
import io.github.andyruban.mongo.WRITE_CONCERN
import io.github.andyruban.helpers.verifyCollectionExists
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.apache.logging.log4j.core.Appender
import org.apache.logging.log4j.core.Core
import org.apache.logging.log4j.core.Filter
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.plugins.Plugin
import org.apache.logging.log4j.core.config.plugins.PluginAttribute
import org.apache.logging.log4j.core.config.plugins.PluginElement
import org.apache.logging.log4j.core.config.plugins.PluginFactory
import org.bson.codecs.configuration.CodecRegistries
import org.bson.codecs.pojo.PojoCodecProvider
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.random.Random

@Plugin(
    name = "MongoDbAppender",
    category = Core.CATEGORY_NAME,
    elementType = Appender.ELEMENT_TYPE
)
class MongoDbAppender(
    name: String,
    filter: Filter?,
    private val connectionString: String,
    private val databaseName: String,
    private val baseCollectionName: String,
    private val rollingInterval: RollingInterval,
    private val batchSize: Int,
    private val flushIntervalMs: Long,
    private val maxQueueSize: Int,
    private val writeConcernStr: String?
) : AbstractAppender(name, filter, null, true, emptyArray()) {
    private lateinit var client: MongoClient
    private lateinit var database: MongoDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var channel: Channel<LogEvent>
    private var worker: Job? = null

    private val dropped = AtomicLong(0)
    private val verifiedCollections = HashSet<String>() // avoid redundant checks


    override fun start() {
        try {
            val pojoCodecProvider = PojoCodecProvider.builder().automatic(true).build()
            val codecRegistry = CodecRegistries.fromRegistries(
                MongoClientSettings.getDefaultCodecRegistry(),
                CodecRegistries.fromProviders(pojoCodecProvider)
            )

            val settings = MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(connectionString))
                .codecRegistry(codecRegistry)
                .build()

            client = MongoClient.create(settings)
            database = client
                .getDatabase(databaseName)
                .withCodecRegistry(codecRegistry)
                .withWriteConcern(parseWriteConcern(writeConcernStr))

            channel = Channel(
                capacity = max(1024, maxQueueSize),
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )

            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            worker = scope.launch { runWorker() }
        } catch (t: Throwable) {
            System.err.println("MongoDbAppender failed to start: ${t.message}")
        }
        super.start()
    }

    override fun append(event: LogEvent?) {
        if (event == null) return
        val immutable = event.toImmutable()
        if (!this::channel.isInitialized) return
        val result = channel.trySend(immutable)
        if (!result.isSuccess) dropped.incrementAndGet()
    }

    override fun stop() {
        try {
            if (this::channel.isInitialized) channel.close()
            worker?.cancel()
            worker?.invokeOnCompletion {
                val lost = dropped.get()
                if (lost > 0) {
                    System.err.println("MongoDbAppender dropped $lost log events due to backpressure.")
                }
            }
        } catch (t: Throwable) {
            System.err.println("MongoDbAppender failed to stop cleanly: ${t.message}")
        } finally {
            try {
                if (this::client.isInitialized) client.close()
            } catch (_: Throwable) {
            }
        }
        super.stop()
    }

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    private suspend fun runWorker() {
        var currentCollection = RollingInterval.getCollectionName(baseCollectionName, rollingInterval)
        var currentCol: MongoCollection<LogEntry> = database.getCollection(currentCollection)
        if (verifiedCollections.add(currentCollection)) {
            runCatching { database.verifyCollectionExists(currentCollection) }
                .onFailure { t ->
                    System.err.println(
                        "MongoDbAppender collection verify failed (continuing): ${t.message}\n${t.stackTraceToString()}"
                    )
                }
        }

        var currentBatch = ArrayList<LogEntry>(batchSize)

        val flushIntervalNs = flushIntervalMs * 1_000_000L
        var nextFlushDeadline = System.nanoTime() + flushIntervalNs

        suspend fun flushBatchResilient(col: MongoCollection<LogEntry>, batch: List<LogEntry>) {
            if (batch.isEmpty()) return
            var attempt = 0
            var delayMs = 100L
            while (true) {
                try {
                    col.insertMany(batch, InsertManyOptions().ordered(false))
                    return
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    attempt++
                    if (attempt >= 5) {
                        dropped.addAndGet(batch.size.toLong())
                        System.err.println(
                            "MongoDbAppender insert failed after $attempt attempts; dropping ${batch.size} events. " +
                                    "Cause: ${t.message}\n${t.stackTraceToString()}"
                        )
                        return
                    }
                    val jitter = (delayMs * 0.2 * Random.nextDouble()).toLong()
                    val sleep = (delayMs + jitter).coerceAtMost(5_000L)
                    System.err.println("MongoDbAppender insert retry #$attempt in ${sleep}ms: ${t.message}")
                    delay(sleep)
                    delayMs = (delayMs * 2).coerceAtMost(5_000L)
                }
            }
        }

        while (true) {
            try {
                var evt: LogEvent? = null
                val now = System.nanoTime()
                val waitMs = ((nextFlushDeadline - now) / 1_000_000L).coerceAtLeast(0L)

                select {
                    channel.onReceiveCatching { r -> evt = r.getOrNull() }
                    onTimeout(waitMs) { /* tick */ }
                }

                if (evt != null) {
                    val entry = try {
                        LogEntry.fromLogEvent(evt!!)
                    } catch (t: Throwable) {
                        System.err.println(
                            "MongoDbAppender mapping error (continuing): ${t.message}\n${t.stackTraceToString()}"
                        )
                        null
                    }
                    if (entry != null) currentBatch.add(entry)
                }

                val now2 = System.nanoTime()
                val shouldFlush = currentBatch.size >= batchSize || now2 >= nextFlushDeadline
                if (shouldFlush) {
                    val targetCollection = RollingInterval.getCollectionName(baseCollectionName, rollingInterval)
                    if (targetCollection != currentCollection) {
                        // roll collection
                        if (currentBatch.isNotEmpty()) {
                            flushBatchResilient(currentCol, currentBatch)
                            currentBatch = ArrayList(batchSize)
                        }
                        currentCollection = targetCollection
                        if (verifiedCollections.add(currentCollection)) {
                            runCatching { database.verifyCollectionExists(currentCollection) }
                                .onFailure { t ->
                                    System.err.println(
                                        "MongoDbAppender collection verify failed (continuing): ${t.message}\n${t.stackTraceToString()}"
                                    )
                                }
                        }
                        currentCol = database.getCollection(currentCollection)
                    } else if (currentBatch.isNotEmpty()) {
                        flushBatchResilient(currentCol, currentBatch)
                        currentBatch.clear()
                    }
                    nextFlushDeadline = now2 + flushIntervalNs
                }

                if (evt == null && channel.isClosedForReceive && currentBatch.isEmpty()) break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                System.err.println("MongoDbAppender worker loop error (continuing): ${t.message}\n${t.stackTraceToString()}")
            }
        }

        try {
            if (currentBatch.isNotEmpty()) flushBatchResilient(currentCol, currentBatch)
        } catch (t: Throwable) {
            System.err.println("MongoDbAppender final flush failed: ${t.message}\n${t.stackTraceToString()}")
        }
        val lost = dropped.get()
        if (lost > 0) {
            System.err.println("MongoDbAppender dropped $lost log events due to backpressure.")
        }
    }

    private fun parseWriteConcern(value: String?): WriteConcern {
        return when (value?.trim()?.uppercase()) {
            "ACKNOWLEDGED", "W1" -> WriteConcern.W1
            "W2" -> WriteConcern.W2
            "W3" -> WriteConcern.W3
            "MAJORITY" -> WriteConcern.MAJORITY
            "UNACKNOWLEDGED", "W0" -> WriteConcern.UNACKNOWLEDGED
            else -> WriteConcern.W1
        }
    }

    companion object {
        @PluginFactory
        @JvmStatic
        fun create(
            @PluginAttribute("name") name: String?,
            @PluginAttribute("connectionString") connectionString: String,
            @PluginAttribute("database") database: String,
            @PluginAttribute("collection") collection: String = DEFAULT_COLLECTION_NAME,
            @PluginAttribute("rollingInterval") rollingInterval: String = ROLLING_INTERVAL,
            @PluginAttribute("batchSize") batchSize: Int = BATCH_SIZE,
            @PluginAttribute("flushIntervalMs") flushIntervalMs: Long = FLUSH_INTERVAL_MS,
            @PluginAttribute("maxQueueSize") maxQueueSize: Int = MAX_QUEUE_SIZE,
            @PluginAttribute("writeConcern") writeConcern: String? = WRITE_CONCERN,
            @PluginElement("Filter") filter: Filter?
        ): MongoDbAppender? {
            if (name.isNullOrBlank()) return null
            val interval = runCatching { RollingInterval.valueOf(rollingInterval) }.getOrDefault(RollingInterval.Day)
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
                writeConcernStr = writeConcern
            )
        }
    }
}