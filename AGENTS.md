# AGENTS.md

> **Rule for editing this file.** Keep it to high-level guidance for AI agents: architecture, how to build, test and
> run, rules to follow, and lasting traps that are hard to discover. It must not need updating as ordinary changes are
> made. Do not add anything that is easy to look up or changes often: counts, version numbers (point to the file that
> defines them), lists of files or classes, line numbers, artifact names, current bugs, documentation typos, or
> observations about today's state.

## Architecture

A single-module Spring Boot application that polls the undocumented local HTTP API of an Enphase Envoy solar gateway,
stores readings in an embedded H2 database and serves a web dashboard.

1. A scheduler triggers a collection once per refresh interval.
2. The gateway service reads the endpoints into one model. Authentication and endpoints depend on the gateway
   firmware: digest authentication before V7, a bearer token over HTTPS from V7.
3. A metric calculator, chosen by configuration, turns the model into metrics.
4. The metrics are published as a Spring event. Each output (for example the database or MQTT) is a
   separate listener; those that send data to external systems are enabled by Spring profiles.

A daily job, which also runs at startup, rolls detailed readings from previous days into summaries and then deletes
them.

The UI is Thymeleaf templates with plain JavaScript and CSS. There is no Node build.

## Build, test, run

Run from the repository root. You need the JDK version set in `pom.xml` (Maven uses `JAVA_HOME` if set) and a Git
checkout, because the build reads the commit id. The wrapper downloads Maven. Quote `-D` arguments as shown.

| Task | Unix | Windows (PowerShell or cmd) |
|---|---|---|
| Compile | `sh mvnw compile` | `.\mvnw.cmd compile` |
| Package without running tests | `sh mvnw package -DskipTests` | `.\mvnw.cmd package "-DskipTests"` |
| All tests (needs Docker and internet) | `sh mvnw test` | `.\mvnw.cmd test` |
| One test class | `sh mvnw test '-Dtest=ClassName'` | `.\mvnw.cmd test "-Dtest=ClassName"` |
| One test method | `sh mvnw test '-Dtest=ClassName#method'` | `.\mvnw.cmd test "-Dtest=ClassName#method"` |
| Exclude test classes | `sh mvnw test '-Dtest=*Test,*Tests,!ClassA,!ClassB'` | `.\mvnw.cmd test "-Dtest=*Test,*Tests,!ClassA,!ClassB"` |

In Git Bash on Windows, use `./mvnw.cmd`.

Tests annotated `@Testcontainers` fail, rather than skip, without Docker. Exclude them if Docker is unavailable, and
say so when you report results.

Run locally with a throwaway database. The default database is a file in the user's home directory, so do not use it
for experiments:

```sh
# Unix
sh mvnw spring-boot:run '-Dspring-boot.run.arguments=--envoy.controller.host=<gateway-host> --spring.datasource.url=jdbc:h2:mem:dev'
```

```powershell
# Windows
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--envoy.controller.host=<gateway-host> --spring.datasource.url=jdbc:h2:mem:dev"
```

The gateway may also need credentials or a different gateway port (`envoy.controller.port`); see `README.md`.

The dashboard uses Spring Boot's default port unless `server.port` is set. Its context path is
`server.servlet.context-path` in `src/main/resources/application.properties`.

## Rules

- **Application logs can contain secrets.** Redact logs before sharing, quoting or committing them, and do not add
  logging of credentials.
- Never commit tokens, passwords or `src/test/resources/secrets.properties`, the optional file that enables tests
  using real credentials. Do not rely on Git ignoring that file; check what is staged before committing.
- Add an output as a new metric event listener behind a Spring profile, not by changing the scheduler.
- Change the database schema only with a new Flyway migration; never edit an existing one. Hibernate only validates
  the schema.
- Test gateway behaviour with WireMock stubs per firmware version, following the existing service tests. Do not
  require a real gateway.
- Every test that starts the full application (`@SpringBootTest`) must activate the `testing` profile and import the
  shared test configuration, which replaces the gateway beans. Without the profile, the scheduler runs and contacts a
  gateway.
- Do not use inline scripts or CDN assets: the Content-Security-Policy blocks them. Use WebJars for third-party
  assets, and pass server values to JavaScript through the `initUI.js` template.

## Traps

- The test `application.properties` replaces the main one instead of merging with it. Add properties that tests need
  to both.
- Listeners run synchronously, so an exception in one stops the remaining listeners for that collection.
- Beans are lazy by default. Startup work needs `@Lazy(false)` or an application-ready listener.
- Energy totals assume one stored reading per refresh interval, so changing the interval or skipping readings skews
  them. The "seconds" setting also accepts milliseconds: large values are not treated as seconds.
- The gateway model has a class named `System`, which hides `java.lang.System` where it is imported.
- Under `spring-boot:run`, devtools enables the H2 console, which relaxes the Content-Security-Policy. Check UI
  changes with `--spring.h2.console.enabled=false` or the packaged jar.
- The H2 file format is tied to the H2 version. An upgrade that changes the format also needs changes to the database
  URLs and to the conversion scripts embedded in the Dockerfiles.
- The Surefire `argLine` uses properties set by the JaCoCo and dependency plugins. Removing either breaks the tests.
- OpenRewrite goals can rewrite source across the whole project. Run them only when asked.
- Dockerfiles that build from the local source run `mvnw`, which fails if it has CRLF line endings. When building such
  an image from a Windows checkout, check first that `mvnw` has LF endings.
