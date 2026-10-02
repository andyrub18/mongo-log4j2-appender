package io.github.andyruban.mongo

internal const val DEFAULT_COLLECTION_NAME = "logs"
internal const val BATCH_SIZE = 500
internal const val ROLLING_INTERVAL = "Day"
internal const val FLUSH_INTERVAL_MS = 2_000L
internal const val MAX_QUEUE_SIZE = 8_192
internal const val WRITE_CONCERN = "W1"
internal const val SHUTDOWN_TIMEOUT_MS = 10_000L
// Zone used to name rolled collections (logs_20261002); timestamps inside documents are always UTC
internal const val TIME_ZONE = "UTC"
internal const val SERIALIZE_OBJECTS = true
internal const val EXCLUDE_FIELDS = ""
// Off: the class is already in loggerName, and location costs a stack walk per event on the logging thread
internal const val INCLUDE_LOCATION = false
// Extra indexes, each paired with utcTimestamp; the utcTimestamp index itself is always created
internal const val INDEXED_FIELDS = ""