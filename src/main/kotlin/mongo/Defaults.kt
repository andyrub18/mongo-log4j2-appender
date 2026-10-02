package io.github.andyruban.mongo

const val DEFAULT_COLLECTION_NAME = "logs"
const val BATCH_SIZE = 500
const val ROLLING_INTERVAL = "Day"
const val FLUSH_INTERVAL_MS = 2_000L
const val MAX_QUEUE_SIZE = 8_192
const val WRITE_CONCERN = "W1"
const val SHUTDOWN_TIMEOUT_MS = 10_000L
// Zone used to name rolled collections (logs_20261002); timestamps inside documents are always UTC
const val TIME_ZONE = "UTC"
const val SERIALIZE_OBJECTS = true
const val EXCLUDE_FIELDS = ""
// Off: the class is already in loggerName, and location costs a stack walk per event on the logging thread
const val INCLUDE_LOCATION = false
// Extra indexes, each paired with utcTimestamp; the utcTimestamp index itself is always created
const val INDEXED_FIELDS = ""