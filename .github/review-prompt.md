Repository EnphaseCollector: a Spring Boot application that polls an Enphase Envoy solar gateway, stores readings in an embedded H2 database, serves a web dashboard and publishes metrics to outputs. This is a fork; large pull requests can bring in upstream changes.

Focus on:
- Correctness and potential bugs
- Security issues (OWASP Top 10, injection, auth, secrets in code or logs)
- Java idioms and best practices
- Test coverage for new logic
- Database changes: only new Flyway migrations, never edits to existing ones
- Breaking changes to configuration properties, stored data or published metrics
