# Changelog

Notable changes to this library, newest first. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and versions follow
[Semantic Versioning](https://semver.org/). Before 1.0, a minor version may include breaking changes;
they are listed under **Changed**.

## [Unreleased]

## [0.4.0] - 2026-12-01

### Upgrading from 0.3.0

- Depend on `io.github.andyrub18:mongo-log4j2-appender:0.4.0`. Log4j configuration files and code need no
  change. Stored documents are the same, except that a Kotlin class that isn't public is now stored by its
  properties instead of as `{}`.
- The appender no longer brings in `kotlinx-coroutines`, `kotlinx-datetime`, `kotlin-reflect`, Reactor, or
  the MongoDB coroutine and reactive-streams drivers. If your application uses one of them without
  declaring it, add it to your own dependencies.
- If your build manages the MongoDB driver's version, as Spring Boot does, that version must be 4.10 or
  later, which means Spring Boot 3.2 or later.
- Queue overflow is now reported at `ERROR` while it happens. If the report appears, those events were
  already being dropped with 0.3.0, only without a word; the README's **High volume** section explains
  what to change.

### Changed

- Kotlin objects are read through their Kotlin metadata, with `kotlin-metadata-jvm` (0.9 MB), instead of
  `kotlin-reflect` (3.6 MB). Stored documents are the same: property names, which members are left out, and
  their order. The first Kotlin object logged costs about 66 ms instead of 220 ms or more.
- A Kotlin class that isn't public, such as a `private` class, is stored by its properties, as a
  package-private Java class already was. `kotlin-reflect` refused to read it, so it was stored as `{}`.
- `kotlinx-datetime` (0.7 MB) is no longer a dependency. Collection names and time zones use `java.time`,
  with the same results. kotlinx-datetime values are still stored as before when your application uses
  the library.
- MongoDB is written through its synchronous Java driver by one worker thread, instead of the Kotlin
  coroutine driver. That drops `kotlinx-coroutines`, Reactor and the reactive-streams driver, and
  `kotlin-reflect`, which the coroutine driver brought in. With the two changes above, the jars an
  application inherits go from 12.1 MB to 5.3 MB, and the appender starts about 6 threads instead of
  about 30. Stored documents, delivery and shutdown behave as before. Measured against 0.3.0 with 16
  threads logging for 30 seconds: at 50,000 events/s, `append()` takes 2.7 µs at the median and 11.6 µs at
  p99 (0.3.0: 4.0 and 17.3 µs). When logging far outpaces what MongoDB can store, the median call takes
  5 µs instead of 8.7 µs, p99 stays near 20 µs, p99.9 drops from 183 to 44 µs, and about 50% more events
  reach MongoDB.

### Fixed

- Queue overflow is reported at `ERROR` as soon as it starts, then at most once a minute while it
  continues, with the number of events dropped since the previous report. It used to be only counted, and
  reported within the total at shutdown, so an application could lose events for hours without a word,
  although the README promised lost events are reported at `ERROR`. The README's new **High volume**
  section explains when events are dropped, how to find out and how to avoid it.

## [0.3.0] - 2026-11-30

### Upgrading from 0.2.0

- Depend on `io.github.andyrub18:mongo-log4j2-appender:0.3.0`, now on Maven Central. Log4j configuration
  files need no change. Code that calls `MongoDbAppender.newBuilder()` needs the new import.
- Several fixes change what gets stored, so queries and dashboards built on 0.2.0 documents may need
  updating:
  - what `log.info(obj)` logs is under `properties.object`, not `properties.args`;
  - `log.error(e)` fills `exception`, with its stack trace, instead of `properties.args`;
  - Java objects and JDK types that were stored as `{}` now have content;
  - `exceptionType` of a nested exception class reads `Outer$Inner`.
- After upgrading, check Log4j's status output at startup. Unknown `rollingInterval` and `writeConcern`
  values are now reported, and a malformed `connectionString` now means no appender is created.

### Changed

- The Maven group and the Kotlin package moved from `io.github.andyruban` to `io.github.andyrub18`, and
  the source moved to [GitHub](https://github.com/andyrub18/mongo-log4j2-appender). Log4j configuration
  files need no change. Code that calls `MongoDbAppender.newBuilder()` needs the new import.
- `exceptionType` is the JVM class name, as the stack trace prints it: `Outer$Inner` for a nested
  exception class (was `Outer.Inner`). For an anonymous exception class it's now set (was `null`).
- `rollingInterval` is read in any letter case, so `month` means `Month` (it used to mean `Day`).
- `rollingInterval="Minute"` is reported as a status warning: it creates 1,440 collections a day.
- Each new collection is created with a single command. The appender used to list every collection
  name in the database first, which grows slower as collections pile up.

### Fixed

- Java objects were stored as empty documents. Only public fields were read, and plain Java classes
  (including Lombok-generated ones) and records keep theirs private. Their public getters, public fields
  and record components are now stored.
- `Optional` values were stored as empty documents. They are now stored as their value, or `null` when
  empty.
- An appender that failed to start discarded every event without counting it in `droppedEventCount`.
  Those events are now counted, and the appender reports once that it isn't running.
- A malformed `connectionString` is now rejected when the configuration is read, so no appender is
  created and Log4j reports it at startup. Before, the appender was created, failed to start, and then
  discarded every event.
- Events near a period boundary could land in the wrong rolled collection. The collection was chosen by
  the clock when a batch was written, so events logged just after midnight could go to the previous
  day's collection, and events still queued at midnight (after an outage, for example) to the next.
  Each event now goes to the collection of the period it was logged in.
- With the root logger at `DEBUG` and SLF4J routed into Log4j, the MongoDB driver's logs about this
  appender's own writes were stored, and each write produced more of them: one application event became
  about 200 documents in 3 seconds, and the stream never stopped. The appender now ignores events from
  `org.mongodb.driver` below `WARN`.
- `log.info(obj)` stored the object under `properties.args`, not `properties.object` as documented, because
  Log4j's garbage-free mode hands it over as a one-argument message. It's now stored under `object`.
- `log.error(e)` stored only the exception's message, as `args: [{ message }]`, and no `exception` field,
  because Log4j passes `e` as the message's object rather than as the event's exception. `e` is now stored
  under `exception`, with its type and stack trace.
- JDK objects without a dedicated mapping, such as `URL`, `Locale`, `ZoneId` or `InetSocketAddress`, were
  stored as empty documents. They're now stored as their `toString()`. `AtomicInteger`, `AtomicLong`,
  `AtomicBoolean`, `LongAdder` and `DoubleAdder` are stored as their current value, and `AtomicReference`
  as its value.
- An unknown `rollingInterval` or `writeConcern` fell back to `Day` or `W1` without a word. It's now
  reported as a status error, as an unknown `timeZone` already was.
- A collection first used while MongoDB was unreachable, at startup for example, never got its indexes
  until the next period or a restart: the index build was tried once. It's now retried in the
  background, with the wait doubling up to a minute, until it succeeds or the appender stops.

## [0.2.0] - 2026-10-05

### Added

- Attributes `timeZone`, `serializeObjects`, `excludeFields`, `includeLocation`, `indexedFields` and
  `shutdownTimeoutMs`. See the configuration table in the [README](README.md#configuration).
- Each collection gets an index on `utcTimestamp`, plus one per `indexedFields` entry.
- `MongoDbAppender.droppedEventCount`: the number of events lost so far.

### Changed

- `writeConcern` defaults to `W1`.
- Defaults now apply to every attribute you leave out. In 0.1.x a missing `collection` stopped the
  appender from starting, and a missing `batchSize` wrote one event per insert.
- Collections are named in UTC unless you set `timeZone` (0.1.x used `America/Port-au-Prince`).
- `source` is no longer stored unless you set `includeLocation="true"`.
- `StructuredDataMessage` metadata moved from `sd.id`, `sd.message`, `sd.type` to
  `sd: { id, message, type }`.
- `java.time` and `java.util.Date` values are stored as BSON dates instead of strings.
- A trailing exception is no longer repeated in `properties.args`.
- Only transient failures (network errors, an unreachable server, replica-set elections) are retried.
  Errors that would fail every time drop the batch immediately.
- Problems are reported through Log4j's status logger instead of `System.err`.
- `MongoDbAppender.create(...)` is replaced by `MongoDbAppender.newBuilder()`. The public API is now
  just the appender, its builder and `droppedEventCount`; the constructor, `LogEntry`,
  `RollingInterval`, the default constants and the helper functions are internal.

### Fixed

- Events still queued when the logger context stops, or when the configuration reloads, are written
  before the connection closes.
- Retrying a batch no longer stores its events twice.
- Events lost to queue overflow are counted correctly.

## [0.1.1] - 2025-10-21

### Fixed

- Timestamps are stored as BSON dates instead of kotlinx-datetime objects.

## [0.1.0] - 2025-10-15

First version.

[Unreleased]: https://github.com/andyrub18/mongo-log4j2-appender/compare/v0.4.0...HEAD
[0.4.0]: https://github.com/andyrub18/mongo-log4j2-appender/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/andyrub18/mongo-log4j2-appender/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/andyrub18/mongo-log4j2-appender/releases/tag/v0.2.0
