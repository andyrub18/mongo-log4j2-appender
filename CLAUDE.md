# CLAUDE.md

A Log4j 2 appender, written in Kotlin, that batches log events and writes them to MongoDB as
queryable documents. Published as `io.github.andyrub18:mongo-log4j2-appender`.

- `README.md` is the user-facing spec: the configuration attributes, the shape of stored documents,
  and the delivery guarantees. Code and README must agree.
- `CONTRIBUTING.md`, imported below, has the commands, a map of the sources, how an event travels
  through the appender, and the rules the code relies on. Treat those rules as invariants.

@CONTRIBUTING.md

## Working in this repository

- Verify changes with `./gradlew test`. The container tests need Docker; if the results show them as
  skipped, say so instead of calling the change tested.
- Fix a bug by first writing a test that fails because of it, in the test class that matches the area
  (`LogEntryMappingTest` for document mapping, `MongoDbAppenderTest` for configuration and lifecycle,
  `RetryPolicyTest` for retries, `MongoDbAppenderContainerTest` for anything that needs MongoDB).
- If a change alters what gets stored (field names, BSON types, where a message's data goes) or how
  an attribute behaves, update `README.md` and add a line under **Unreleased** in `CHANGELOG.md` in the
  same commit.
- A new way for an event to be lost must add to `dropped` and report through `StatusLogger`; silent
  loss is the worst failure this library can have.
- Don't change `version`, create or push tags, or run any `publish` task other than
  `publishToMavenLocal`. Releases are the maintainer's decision.
- Never write credentials into the repository. Publishing secrets live in
  `~/.gradle/gradle.properties`, outside it.
