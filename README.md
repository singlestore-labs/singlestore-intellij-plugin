# SingleStore IntelliJ Plugin

Provides SingleStore SQL completion and semantic highlighting for `.s2db.sql` files using the bundled [SingleStore language server](https://github.com/singlestore/language-server) WebAssembly build. The plugin uses native JetBrains editor APIs and runs the WASM module locally in JCEF; no language-server process, TCP endpoint, WebSocket, or JetBrains LSP subscription is required.

## Requirements

- IntelliJ IDEA Community 2024.3.6 with a JCEF-capable JetBrains Runtime has been tested. Other IDE versions and products have not been validated.
- A graphical environment and JCEF-enabled runtime are required. The plugin reports an error if JCEF is unavailable.
- A SingleStore database is optional; it is used only for schema-aware suggestions.

## Configuration

Open **Settings → Tools → SingleStore Language Server**.

Set the database host, port, username, password and optional database name to enable schema-aware completions. The bundled SingleStore JDBC driver connects directly to the database; credentials are not sent to the WASM module. **Use SSL** enables TLS with certificate and hostname verification. Database settings, including the password, are stored in the IDE's `singlestore-lsp.xml` settings file.

Clear the database host to disable database connections. The default host is `127.0.0.1`. Without a database connection, grammar-based completion and highlighting remain available. Database version detection may delay initial startup while a configured database is unreachable. Schema is refreshed on startup and every five minutes; a failed refresh is reported in the IDE.

Enable **Enable for all .sql files** to associate ordinary `.sql` files with the SingleStore file type instead of other SQL tooling. Settings changes apply without restarting the IDE; changing database settings restarts the local WASM host.

The supplied WASM build does not provide usable diagnostics or hover information. This plugin does not offer those features.

## Development

A JDK 17 or newer is required for Gradle. Run `./gradlew test` for headless tests and `./gradlew buildPlugin` to build the distributable ZIP.

The JCEF integration tests require a graphical display and a JetBrains Runtime 21 with JCEF. Supply that runtime as a Gradle Java toolchain and run `./gradlew test -PjcefTest`. Headless test runs skip those tests.

## Third-party components

The bundled WASM server is distributed under Apache-2.0, and its Go runtime under the Go license; both license texts are in `src/main/resources/wasm`. The bundled [SingleStore JDBC driver](https://github.com/memsql/S2-JDBC-Connector) is LGPL-2.1-or-later; its source and license are available from that project.

## Release

Push a version tag to trigger the [release workflow](.github/workflows/release.yml). Required repository secrets: `PUBLISH_TOKEN`, `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD`.
