# Mongo Log4j2 Appender

A Log4j 2 appender that writes log events to MongoDB as structured documents you can query.
Objects you log become nested documents, dates become BSON dates, and each collection is indexed
for time-range queries. Events are batched and written by a background worker, so logging calls
never wait on the database.

```kotlin
log.info("order placed {}", order)
```

```js
db.app_logs_202610.find({ "properties.args.customer.name": "alice" })
```

## Requirements

- Java 21 or later
- Log4j 2 (`log4j-core`, provided by your application; built against 2.26.1)
- MongoDB Java driver 4.10 or later (`mongodb-driver-sync`, a dependency; built against 5.13)
- MongoDB (tested against MongoDB 8)

The MongoDB driver and kotlin-metadata-jvm come in as dependencies. If your application uses MongoDB too,
for example through Spring Data, Spring Boot's dependency management keeps every MongoDB driver jar at
Spring Boot's version. That version must be 4.10 or later, which means Spring Boot 3.2 or later.

## Installation

Gradle:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.andyrub18:mongo-log4j2-appender:0.3.0")
}
```

Maven:

```xml
<dependency>
  <groupId>io.github.andyrub18</groupId>
  <artifactId>mongo-log4j2-appender</artifactId>
  <version>0.3.0</version>
</dependency>
```

## Quick start

`log4j2.xml`:

```xml
<Configuration status="warn">
  <Properties>
    <Property name="MONGO_URI">mongodb://localhost:27017</Property>
  </Properties>
  <Appenders>
    <MongoDbAppender name="MongoDb"
                     connectionString="${MONGO_URI}"
                     database="logs"
                     collection="app_logs"
                     rollingInterval="Month"
                     timeZone="America/Port-au-Prince"
                     excludeFields="password,*token,*secret"
                     indexedFields="level,loggerName"/>
  </Appenders>
  <Loggers>
    <Root level="info">
      <AppenderRef ref="MongoDb"/>
    </Root>
  </Loggers>
</Configuration>
```

Create one logger per class, so `loggerName` holds the class name:

```kotlin
class OrderService {
    private val log = LogManager.getLogger()   // loggerName = "com.example.orders.OrderService"

    fun place(order: Order) {
        log.info("order placed {}", order)     // order is stored as a nested document
    }
}
```

In Java: `private static final Logger log = LogManager.getLogger();`

## Configuration

Every option is an attribute of the `<MongoDbAppender>` element. `${...}` property substitution works
as usual. A `<Property>` element nested *inside* the appender is ignored.

| Attribute | Default | Description |
| --- | --- | --- |
| `name` | *required* | Appender name. |
| `connectionString` | *required* | MongoDB connection string. Hidden from Log4j's debug output. |
| `database` | *required* | Database name. |
| `collection` | `logs` | Base collection name; a date suffix is added (see [Collections](#collections-and-indexes)). |
| `rollingInterval` | `Day` | `Year`, `Month`, `Day`, `Hour` or `Minute`, in any letter case. An unknown value falls back to `Day` with a status error. `Minute` creates 1,440 collections a day and is reported as a status warning. |
| `timeZone` | `UTC` | IANA zone used for the collection date suffix (the date each event was logged), e.g. `America/Port-au-Prince`. An unknown zone falls back to UTC with a status error. Timestamps inside documents are always UTC. |
| `batchSize` | `500` | Events per insert. Minimum 1. |
| `flushIntervalMs` | `2000` | Maximum time an event waits before its batch is written. Minimum 1. |
| `maxQueueSize` | `8192` | Events held in memory while waiting to be written. When full, the oldest event is dropped and reported (see [High volume](#high-volume)). Minimum 256. |
| `writeConcern` | `W1` | `W1` (or `ACKNOWLEDGED`), `W2`, `W3`, `MAJORITY`, `W0` (or `UNACKNOWLEDGED`), case-insensitive. An unknown value falls back to `W1` with a status error. With `W0` the server reports no errors, so documents it rejects are lost silently. |
| `shutdownTimeoutMs` | `10000` | How long shutdown waits for queued events to be written before discarding them. `0` means don't wait. |
| `serializeObjects` | `true` | Store logged objects as nested documents of their properties (see [How values are stored](#how-values-are-stored)). `false` stores their `toString()`. |
| `excludeFields` | *(none)* | Comma-separated field names left out of stored documents at any depth. Case-insensitive; `*` matches any characters, so `*token` also drops `apiToken`. |
| `includeLocation` | `false` | Store the caller's class, method, file and line under `source`. Costly, see [Performance](#performance). |
| `indexedFields` | *(none)* | Comma-separated fields to index, each paired with `utcTimestamp`. Nested paths work, e.g. `properties.args.customer.name`. |

A `<Filter>` element can be nested inside the appender, as with any Log4j appender.

### The MongoDB driver's own logs

The MongoDB driver logs its activity under `org.mongodb.driver`, and at `DEBUG` it logs every command
it sends, this appender's inserts included. If your application routes SLF4J into Log4j (Spring Boot
with Log4j does) and those events were stored, each write would produce more events to write, without
end.

So this appender ignores events from `org.mongodb.driver` and its sub-loggers below `WARN`. The
driver's warnings and errors are stored like any other event; they may come from your application's own
use of MongoDB. Ignored events don't count toward `droppedEventCount`, and your other appenders still
receive them as configured.

## Stored documents

For example, `log.info("order placed {}", order)` with a `requestId` in the ThreadContext and
`excludeFields="password"` stores:

```json
{
  "_id": { "$oid": "6ac00d681b380fb93fa71406" },
  "utcTimestamp": { "$date": "2026-10-02T20:00:39.943Z" },
  "level": "INFO",
  "loggerName": "com.example.orders.OrderService",
  "threadName": "http-nio-8080-exec-3",
  "threadId": 41,
  "threadPriority": 5,
  "contextMap": { "requestId": "7f3c2a" },
  "renderedMessage": "order placed Order(id=42, customer=Customer(name=alice, password=s3cret), items=[A1, B2], placedAt=2026-10-02T14:30:00Z)",
  "properties": {
    "args": [
      {
        "customer": { "name": "alice" },
        "id": 42,
        "items": ["A1", "B2"],
        "placedAt": { "$date": "2026-10-02T14:30:00Z" }
      }
    ]
  }
}
```

`log.error("payment failed for order {}", 42, e)` adds an `exception` field, and the exception is
not repeated in `args`. `log.error(e)` stores `e` under `exception` too, with its stack trace, even
though Log4j's own layouts print none for that call:

```json
"renderedMessage": "payment failed for order 42",
"properties": { "args": [42] },
"exception": {
  "exceptionType": "java.lang.IllegalStateException",
  "message": "card declined",
  "stackTrace": "java.lang.IllegalStateException: card declined\n\tat ..."
}
```

Fields that would be empty are left out: `marker` appears only when the event has one, `exception`
only when one was logged, and `source` only with `includeLocation="true"`.

### What goes in `properties`

| Message | `properties` |
| --- | --- |
| `log.info("text {} {}", a, b)` | `args: [a, b]` |
| `log.info(obj)`, `ObjectMessage(obj)` | `object: obj` |
| `log.error(e)` | `{}`; `e` goes under `exception` |
| `MapMessage` / `StringMapMessage` | the map's entries |
| `StructuredDataMessage` | the map's entries, plus `sd: { id, message, type }` |
| A message that renders as a JSON object | the parsed JSON |
| Plain text | `{}` |

### How values are stored

| Value | Stored as |
| --- | --- |
| `String`, `Boolean`, numbers (`Byte`, `Short`, `Int`, `Long`, `Float`, `Double`, unsigned types) | the matching BSON type |
| `BigDecimal`, `BigInteger` | `Decimal128` |
| `java.time.Instant`, `ZonedDateTime`, `OffsetDateTime`, `java.util.Date`, `Calendar`, `kotlin.time.Instant` | BSON date (millisecond precision) |
| `LocalDateTime` (java.time and kotlinx) | BSON date, read as UTC |
| `LocalDate`, `LocalTime` | ISO-8601 string, e.g. `"2026-10-02"` |
| Enums | their name |
| `UUID`, `ObjectId`, `ByteArray` | binary UUID, ObjectId, binary |
| Maps, collections, arrays | sub-documents and arrays |
| BSON values | as-is |
| `Optional`, `AtomicReference` | its value, or `null` when empty |
| `AtomicInteger`, `AtomicLong`, `AtomicBoolean`, `LongAdder`, `DoubleAdder` | its current value, as a number or boolean |
| Exceptions passed as arguments | `{ message, cause }` |
| Other JDK classes (`URL`, `Locale`, `ZoneId`, `InetSocketAddress`, `Thread`, ...) | their `toString()`; their getters are never called |
| Kotlin classes | a sub-document of their public properties |
| Java classes | a sub-document of their public getters (`getName()` → `name`, `isPaid()` → `paid`) and public fields; for a record, its components |

kotlinx-datetime values (`LocalDateTime`, `LocalDate`, `LocalTime`, `DatePeriod`, `DateTimePeriod`,
`TimeZone`) are recognized when your application uses kotlinx-datetime. The appender doesn't bring the
library itself.

With `serializeObjects="false"`, Kotlin and Java objects are stored as their `toString()` instead.
Properties that are `null`, or whose getter throws, are left out.

Getters run on the logging thread when the event is logged. A getter that does real work, such as
loading a lazy JPA association, does that work then. Leave such properties out with `excludeFields`.

Nesting stops at 8 levels; deeper values are stored as their `toString()`. This also cuts off
cyclic object graphs. Dots and `$` in field names are replaced with `-` and `_`.

### Sensitive data

`excludeFields` keeps matching fields out of `properties` and `contextMap`, and an excluded property's
getter is never called. It does **not** change `renderedMessage`. That is Log4j's formatted text, built
with `toString()`, exactly as your console or file appenders print it. A Kotlin data class's default
`toString()` prints every field, so override `toString()` on classes that hold secrets.

## Collections and indexes

Events go to `{collection}_{suffix}`, where the suffix is the date the event was logged, in `timeZone`:

| `rollingInterval` | Example collection |
| --- | --- |
| `Year` | `app_logs_2026` |
| `Month` | `app_logs_202610` |
| `Day` | `app_logs_20261002` |
| `Hour` | `app_logs_2026100214` |
| `Minute` | `app_logs_202610021430` |

The date comes from the event's own timestamp, not from when it's written. An event logged at
23:59:59.900 but written after midnight still goes to that day's collection, so querying one
collection finds every event of its period.

Every collection the appender writes to gets an index on `{ utcTimestamp: -1 }`, plus
`{ <field>: 1, utcTimestamp: -1 }` for each entry in `indexedFields`. Indexes are built in the
background: indexing a large existing collection never stops events from being written, and on a new
collection it is instant. Each extra index makes inserts a little slower, so only index fields you
filter on.

If MongoDB can't be reached when a collection is first used, the appender keeps trying to build its
indexes in the background until it succeeds or stops. The wait between attempts doubles, up to a
minute. It reports the first failure at `WARN`. An error that another attempt can't fix, such as
missing permissions or an invalid `indexedFields` entry, is reported once and not retried.

### Example queries

```js
// Errors in the last hour, newest first
db.app_logs_202610.find({ level: "ERROR", utcTimestamp: { $gte: new Date(Date.now() - 60 * 60 * 1000) } })
                  .sort({ utcTimestamp: -1 })

// Everything logged by one class
db.app_logs_202610.find({ loggerName: "com.example.orders.OrderService" })

// A field of a logged object
db.app_logs_202610.find({ "properties.args.customer.name": "alice" })

// A date-range query on a logged java.time.Instant
db.app_logs_202610.find({ "properties.args.placedAt": { $gte: ISODate("2026-10-02") } })

// All log lines of one request
db.app_logs_202610.find({ "contextMap.requestId": "7f3c2a" })
```

## Delivery and failures

- **On the logging thread**, the event is converted to a document and put in a bounded in-memory
  queue. Nothing waits on MongoDB.
- **One background thread**, `MongoDbAppender-<name>`, writes batches when `batchSize` is reached or
  `flushIntervalMs` passes.
- **When the queue is full**, the oldest events are dropped to make room for new ones. The appender
  reports it at `ERROR` as soon as it starts, then at most once a minute while it continues. See
  [High volume](#high-volume).
- **Network errors, MongoDB being unreachable and replica-set elections** are retried up to 5 times
  with increasing delays. Each event carries its own `_id`, so a retried batch never stores
  duplicates.
- **Errors that would fail every time** (a rejected command, a document the driver cannot encode)
  drop the batch at once. Documents the server rejects one by one, for example by a schema validator,
  are dropped individually and the rest of the batch is kept.
- **On shutdown**, the appender writes what is still queued, waiting up to `shutdownTimeoutMs`, then
  closes its MongoDB connection. Configuration reloads do the same for the old appender.
- **A malformed `connectionString`** means no appender is created, as with a missing required
  attribute. Log4j reports it at startup, and the message leaves out the connection string, since it
  may hold a password.
- **If the appender fails to start** for any other reason, it reports why, then counts every event it
  receives as dropped. It reports that once, not once per event.

The appender reports problems through Log4j's status logger. Lost events are reported at `ERROR`,
which Log4j shows by default, and on shutdown the appender reports the total it lost. Retries and
other recovered problems are reported at `WARN`; use `<Configuration status="warn">` to see them. In
code, `MongoDbAppender.droppedEventCount` gives the total number of events lost so far (see
[Finding out](#finding-out)).

## High volume

Logging never waits for MongoDB. The other side of that promise is that when your application logs
faster than MongoDB can store events, the appender drops events rather than slow your application
down. This section explains when that happens, how you find out, and what you can change.

### When events are dropped

- **Below the rate MongoDB can store, never.** The queue stays nearly empty.
- **A burst above that rate is absorbed by the queue**, which holds `maxQueueSize` events (8,192 by
  default) and empties again once the burst is over.
- **A sustained rate above it loses the difference.** Once the queue is full, each new event pushes out
  the oldest one still waiting. A larger queue only delays the first drop; it doesn't let more events
  through.
- **While MongoDB is unreachable**, nothing is written. The queue fills at your logging rate, then
  keeps only the most recent `maxQueueSize` events, which are written once MongoDB is back. At 1,000
  events/s, the default queue covers about 8 seconds of outage. Meanwhile the worker keeps trying the
  batch it holds: each batch is tried 5 times, then dropped, which takes about two and a half minutes
  with the driver's default 30-second server selection timeout.
- **At startup**, nothing is written until the appender has connected to MongoDB. At 20,000 events/s
  the default queue fills in 0.4 seconds, which can be less than connecting takes. If your application
  logs heavily from its first second, raise `maxQueueSize`.

### What sets the rate

One background thread writes one batch at a time, so the rate depends on how long a batch takes:

- the network round trip to MongoDB, since each batch waits for the server's answer;
- `writeConcern`: `MAJORITY` waits for most of the replica set, `W1` (the default) only for the
  primary;
- the size of your documents, and how many `indexedFields` you have, since every index is updated on
  every insert;
- MongoDB's own load and disks;
- CPU on your side: the worker thread competes with your application's threads, the logging ones
  included.

For a sense of scale, on a laptop (Intel i5-1240P, 16 logical cores) with MongoDB 8 running locally
and small documents holding a nested object, the worker stored over 100,000 events/s while the CPU was
otherwise idle. With 16 threads logging a steady 50,000 events/s for 30 seconds, nothing was dropped.
When those threads logged as fast as they could, over a million events/s, they left the worker so
little CPU that it stored about 35,000 events/s, and the rest were dropped. With MongoDB across a
network, each batch also waits for a round trip, so measure with your own setup before relying on a
number.

### Finding out

- The appender reports overflow at `ERROR` through Log4j's status logger as soon as it starts, then at
  most once a minute while it continues, each time with the number dropped since the previous report:

  ```text
  MongoDbAppender MongoDb dropped 1520 events, oldest first, because its queue was full (maxQueueSize 8192): events arrive faster than they are written. Reported at most once a minute
  ```

- On shutdown, it reports the total number of events it lost, for any reason.
- `droppedEventCount` gives that total in code, for a metric or a health check:

  ```kotlin
  // LoggerContext from org.apache.logging.log4j.core
  val context = LogManager.getContext(false) as LoggerContext
  val dropped = context.configuration.getAppender<MongoDbAppender>("MongoDb")?.droppedEventCount ?: 0L
  ```

  Look the appender up each time you read the count: reloading the configuration replaces the
  appender, and the new one counts from 0.

### Keeping up

Roughly in order of payoff:

1. **Send MongoDB only what you'll query.** Give its `AppenderRef` a level, such as
   `<AppenderRef ref="MongoDb" level="info"/>`, and leave `DEBUG` to your file appenders. A
   `BurstFilter` on the appender caps the rate of lower-level events and lets errors through. Events a
   filter rejects never reach the appender, so they aren't counted as dropped.
2. **Raise `batchSize`**, for example to 2,000, when MongoDB is across a network. Each batch costs one
   round trip, so larger batches cost fewer per event.
3. **Raise `maxQueueSize`** to ride out longer bursts, outages and startup. Each queued event holds its
   document in memory, so the queue's memory use grows with it.
4. **Keep inserts cheap:** the default `writeConcern="W1"` rather than `MAJORITY`, and only the
   `indexedFields` you filter on.
5. **Split the load across appenders.** Each has its own worker thread and connection, so two
   appenders fed by different loggers write in parallel, even to the same collection.

## Performance

The appender does its MongoDB work on one background thread; with the MongoDB driver's own monitoring
threads, it adds about six threads to your application. What remains on your logging thread is
converting the event to a document, measured at about 0.8 µs per call for a small object.

Caller location is the expensive part of logging. With `includeLocation="true"`, Log4j walks the call
stack on every log call to find the caller's method and line; in measurement this made each call about
10× slower (8.5 µs instead of 0.8 µs). That's why it is off by default; the class is already in
`loggerName`. The same cost applies to `%C`, `%M`, `%L`, `%F` and `%l` in a `PatternLayout` of any of
your other appenders, whereas `%c` (the logger name) is free.

## Changes and upgrading

[CHANGELOG.md](CHANGELOG.md) lists what changed in each version, including what to adjust when you
upgrade from 0.1.x.

## Contributing

Building, testing and the rules the code relies on are in [CONTRIBUTING.md](CONTRIBUTING.md). Bugs and
ideas go in [GitHub issues](https://github.com/andyrub18/mongo-log4j2-appender/issues).

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
