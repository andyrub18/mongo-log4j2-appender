# Contributing

This guide covers building and testing the library, how it works inside, the rules the code relies
on, and how releases are made. For what the library does and how to configure it, see the
[README](README.md).

## Setup

- **JDK**: Gradle runs on JDK 17 or later. The library compiles with a Java 21 toolchain, which Gradle
  downloads if you don't have one installed.
- **Docker**, for the tests that run against a real MongoDB through Testcontainers. Without Docker
  those tests are *skipped*, not failed, so a green build without Docker hasn't tested the database
  path.

## Commands

| Command | What it does |
| --- | --- |
| `./gradlew test` | Run all tests |
| `./gradlew test --tests 'io.github.andyrub18.LogEntryMappingTest'` | Run one test class |
| `./gradlew build` | Compile, test and package |
| `./gradlew test -PtestMongoDriver=4.10.2` | Run the tests on the oldest MongoDB driver the appender supports |
| `./gradlew publishToMavenLocal` | Install into `~/.m2` to try the library from another project |

To check that the container tests really ran, look at `build/reports/tests/test/index.html` or count
the `skipped` attribute in `build/test-results/test/*.xml`.

## Layout

| File | What's in it |
| --- | --- |
| `src/main/kotlin/MongoDbAppender.kt` | The Log4j plugin: its `Builder` (the XML attributes), lifecycle, worker thread and retry policy |
| `src/main/kotlin/helpers/DropOldestQueue.kt` | The bounded queue between logging threads and the worker; when full, the oldest entry makes room |
| `src/main/kotlin/helpers/ThrottledReport.kt` | Turns a growing count, such as queue overflow, into a report at most once per interval |
| `src/main/kotlin/mongo/LogEntry.kt` | Turns a `LogEvent` into the stored document, including which message type goes where under `properties` |
| `src/main/kotlin/helpers/MongoDbDocumentHelpers.kt` | Converts logged values to BSON (`toBsonValue`) and applies `excludeFields` (`BsonMapping`) |
| `src/main/kotlin/helpers/PropertyReaders.kt` | Which properties of a Kotlin or Java object get stored, and how they're read |
| `src/main/kotlin/helpers/KotlinxDateTimeBson.kt` | How kotlinx-datetime values are stored, for applications that have the library |
| `src/main/kotlin/helpers/MongoDbHelpers.kt` | Collection and index setup |
| `src/main/kotlin/mongo/RollingInterval.kt` | Collection names (`app_logs_202610`, ...) |
| `src/main/kotlin/mongo/Defaults.kt` | Default value of every attribute |
| `src/test/kotlin/TestSupport.kt` | Helpers that build Log4j configurations the way a real `log4j2.xml` does |

Source directories follow the package structure without the common root `io.github.andyrub18`, as the
Kotlin coding conventions recommend.

## How an event travels

1. `MongoDbAppender.append()` runs on the application's logging thread. It first ignores the MongoDB
   driver's own events below `WARN` (`isDriverChatter`), which would otherwise feed back into the
   appender. `LogEntry.fromLogEvent()` then converts the event to BSON immediately, because logged
   objects can change afterwards and Log4j reuses its message objects. The entry goes into a bounded
   queue (`DropOldestQueue`) without waiting; when the queue is full, the oldest entry is dropped and
   counted. The worker reports the overflow (`overflowReport`), so the logging thread only counts.
2. One worker thread (`runWorker`, named `MongoDbAppender-<name>`) collects entries into a batch and
   writes it with the MongoDB synchronous driver when `batchSize` is reached or `flushIntervalMs`
   passes. `writeBatch` splits the batch by the collection each event belongs to, which depends on the
   event's own timestamp, not on when it's written.
3. `flushBatchResilient` inserts the batch unordered and retries only transient failures
   (`isTransient`). Each entry gets its `_id` in `LogEntry`, not from the driver, so a retried batch
   can't store an event twice.
4. `stop()` closes the queue, waits up to `shutdownTimeoutMs` for the worker to write what's left,
   then closes the MongoDB client. If the worker hasn't finished by then, `stop()` interrupts it and
   counts whatever it was holding, and whatever was still queued, as dropped.

## Rules the code relies on

- **Never block or throw on the logging thread.** `append()` must return quickly even when MongoDB is
  down or slow.
- **Count every lost event.** Any path where an event doesn't reach MongoDB adds to `dropped`, which
  users read as `droppedEventCount`.
- **Report problems through Log4j's `StatusLogger`:** `ERROR` for lost events, `WARN` for problems the
  appender works around. Never use `System.out`, `System.err` or a regular Log4j logger, which could
  route the message back into this appender.
- **An interrupt means `stop()` gave up waiting.** It can land in a wait (`InterruptedException`) or in
  the driver (`MongoInterruptedException`); `isInterruption()` recognizes both. Let it end the worker,
  and count every event not yet written. Never treat it as an ordinary insert failure to retry.
- **kotlinx-datetime is optional** (`compileOnly`). Only `KotlinxDateTimeBson` may refer to it, and only
  once `KOTLINX_DATETIME_PRESENT` has found it on the class path. `WithoutKotlinxDateTimeTest` runs the
  appender without the library and fails if any other class needs it.
- **MongoDB driver 4.10 or later.** The library is compiled against the BOM's driver, but an application
  whose build manages the driver's version, as Spring Boot does, runs it on that version instead. Use no
  driver API added after 4.10, nor one whose signature changed since: `MongoDatabase.listCollectionNames()`
  returns a different type from 5.0, for example. Name newer error labels as strings, as `isTransient`
  does. After changing driver calls, run `./gradlew test -PtestMongoDriver=4.10.2`.
- **Keep the public API small.** Explicit API mode is on, so every public declaration must say so.
  Make new declarations `internal` unless users need them. Today the public API is the appender, its
  `Builder` and `droppedEventCount`.
- **Builder attributes:** the field initializers are the real defaults, because Log4j sets only the
  attributes present in the configuration. Each attribute needs `@JvmField` and a `setX` method that
  returns `Builder`, or Log4j's annotation processor (run through kapt) fails the build.
- **The stored document is a contract.** Users write queries and indexes against its field names and
  BSON types. Changing either needs a README update and a CHANGELOG entry under **Changed**.

## Tests

- Configure appenders through `mongoConfiguration()` or `startLoggerContextFromXml()` from
  `TestSupport.kt`, so attributes go through Log4j's plugin machinery exactly as in a `log4j2.xml`.
- Test how events become documents by calling `LogEntry.fromLogEvent` directly; no database needed.
- Put behavior that involves MongoDB in `MongoDbAppenderContainerTest`.
- A bug fix comes with a test that fails without the fix.

## Making changes

- Keep each commit to one change, with a message that says what changed and why.
- Follow the Kotlin official code style (`kotlin.code.style=official`, which IntelliJ's formatter applies):
  lines of at most 120 characters, and `Duration` arguments for timeouts and waits
  (`Thread.sleep(Duration.ofMillis(500))`), not bare milliseconds. Leave no compiler or IDE warnings behind.
- When user-visible behavior changes, update the README and add a line to `CHANGELOG.md` under
  **Unreleased**.
- Before opening a pull request, run `./gradlew build` with Docker available, so the container tests
  run instead of being skipped.

## Releasing

Maintainers only.

1. Set `version` in `build.gradle.kts`, and move the **Unreleased** section of `CHANGELOG.md` under
   that version and today's date.
2. Make sure `~/.gradle/gradle.properties` (never a file in this repository) contains
   `mavenCentralUsername` and `mavenCentralPassword` (a Central Portal user token), plus
   `signingInMemoryKey` and `signingInMemoryKeyPassword` (an ASCII-armored GPG private key and its
   passphrase).
3. Run `./gradlew publishToMavenCentral`, then release the deployment in the
   [Central Portal](https://central.sonatype.com/publishing/deployments).
4. Tag the release and push the tag: `git tag -a vX.Y.Z -m X.Y.Z && git push origin vX.Y.Z`.

The `io.github.andyrub18` namespace has to be verified in the Central Portal before the first release
under it.
