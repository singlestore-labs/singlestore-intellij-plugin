# SingleStore IntelliJ Plugin

Provides SingleStore SQL completion and semantic highlighting for `.s2db.sql` files using the bundled [SingleStore language server](https://github.com/singlestore/language-server) WebAssembly build. The plugin uses native JetBrains editor APIs and runs the WASM module locally in JCEF; no language-server process, TCP endpoint, WebSocket, or JetBrains LSP subscription is required.

## Requirements

- The legacy build targets IntelliJ IDEA 2024.3 through 2025.3; the modern build targets 2025.3.1 through 2026.3. A JCEF-capable JetBrains Runtime is required.
- IntelliJ IDEA Community 2024.3.6 has been tested interactively. Other IDE versions and products may not have been tested interactively.
- A graphical environment and JCEF-enabled runtime are required. The plugin reports an error if JCEF is unavailable.
- A SingleStore database is optional for language features, and required for schema-aware suggestions and query execution.

## Configuration

Open the **SingleStore** tool window on the left to add, edit, delete, activate or deactivate named connections. Double-click a connection to toggle its active state. Connections and the active selection are shared across projects; only one connection is active at a time. Use **Test connection** in the form to check settings without saving. When editing, leave the password blank to keep it, or select **Remove saved password** to clear it.

The connection list shows a green icon when a JDBC connection has been established and a red icon when disconnected. The status reflects the latest observed connection activity, not a continuous health check; an active connection can remain disconnected if its database is unreachable. Activating a connection starts the local host and attempts database access in the background. Opening the tool window also starts the host for an existing active connection.

Enter the host, port, username, optional password and database to enable schema-aware completions. The bundled SingleStore JDBC driver connects directly to the database; credentials are not sent to the WASM module. **Use SSL** enables TLS with certificate and hostname verification. Connection profiles are stored in the IDE's `singlestore-lsp.xml` settings file; passwords use the IDE Password Safe. Existing single-connection settings are migrated to an active profile.

With no active connection, grammar-based completion and highlighting remain available. Database version detection may delay initial startup while an active database is unreachable. Schema is refreshed on startup and periodically; a failed refresh is reported in the IDE. Activating a connection selects it for schema access; it does not guarantee that the server is reachable.

Suggestions returned by the SingleStore language server are matched case-insensitively, regardless of the IDE's completion case-sensitivity setting.

Expand the active connection in the tool window to browse the schema returned by the language server's metadata refresh, including databases, tables, columns and other available objects. Use **Refresh schema** in the toolbar to refresh it immediately. A failed refresh retains the last successfully displayed schema; switching or deactivating the connection clears it.

In **Settings → Tools → SingleStore Language Server**, choose a schema refresh interval of 1, 5 (default), 10 or 30 minutes, or **Never (0)** to disable periodic refreshes. The initial fetch and manual refresh remain available. Changes take effect without restarting the connection. Choose a **File name pattern** (default `*.s2db.sql`, or `*.sql`) or enter a custom filename pattern using `*` and `?` wildcards. Matching is case-insensitive, applies to the filename rather than the path, and uses SingleStore SQL instead of other language support for those files. Switching, editing or deactivating the active connection restarts the local WASM host without restarting the IDE.

Customize each language-server semantic token color in **Settings → Editor → Color Scheme → SingleStore SQL**. By default, each token type inherits the active color scheme's corresponding editor style; overrides are saved in the selected color scheme.

## Running SQL

Activate a connection, then press **Ctrl+Enter** (**Cmd+Enter** on macOS) in a SingleStore SQL editor, or right-click and choose **Execute SingleStore Selection or Current Query**. With a selection, statements in the selected text run sequentially; otherwise, the statement at the caret runs. The parser recognizes line-level `DELIMITER` commands, quoted text and SQL comments. Execution stops at the first error.

Results and update counts appear in a separate editor tab. Result sets show at most 200 rows by default; change **Maximum result rows** in **Settings → Tools → SingleStore Language Server**. The tab indicates when more rows are available. This is a result-display limit, not a SQL `LIMIT` clause.

Queries use a dedicated connection that persists across runs, so session variables and transactions are retained. Switching, editing, deleting or deactivating the active connection closes that session; uncommitted changes may be lost. Statements already running are not cancelled by closing the results tab or switching connections, but remaining statements in a batch are stopped. Only one query batch can run at a time.

The **Query History** panel beneath connections lists each attempted statement, including failed statements, newest first. Select an entry to see its full SQL, then double-click it, press Enter, or use **Run selected query** to run it against the currently active connection. Queries skipped after an error or before connecting are not recorded. History is shared across projects for the current IDE session only and is lost when the IDE closes.

The bundled 0.2.2 server can report incorrect token positions after unquoted non-ASCII characters it does not recognize. Quoted Unicode strings and comments are supported.

The supplied WASM build does not provide usable diagnostics or hover information. This plugin does not offer those features.

## Development

Use JDK 21 for Gradle. Select `-PideVariant=legacy` (the default) or `-PideVariant=modern`. Run `./gradlew test buildPlugin verifyPluginStructure verifyPluginProjectConfiguration verifyPlugin -PideVariant=legacy` and repeat for `modern`. Plugin Verifier downloads the configured IDEs and reports use of the experimental `FileTypeOverrider` API. The deliberately bounded compatibility ranges produce an `until-build` configuration warning.

The variants have distinct versions: the legacy ZIP uses a `-legacy` suffix and the modern ZIP uses the base version. The modern descriptor requires `com.intellij.modules.jcef`; older IDEs provide JCEF as part of the platform. IDE compatibility outside the verified range is not advertised.

The JCEF integration tests require a graphical display and a JetBrains Runtime 21 with JCEF. Supply that runtime as a Gradle Java toolchain and run `./gradlew test -PjcefTest`. Headless test runs skip those tests.

## Third-party components

The bundled WASM server and its Go dependencies, and the bundled JDBC driver, are listed with license texts and source links in `src/main/resources/wasm/THIRD-PARTY-NOTICES` and `src/main/resources/wasm/licenses`.

## Release

The first Marketplace upload must be made manually. After the listing is established, pushing a stable `vMAJOR.MINOR.PATCH` tag triggers the [release workflow](.github/workflows/release.yml): both variants must pass tests and verification before they are signed and published, legacy first. Prerelease tags are not published by this workflow. Required repository secrets: `PUBLISH_TOKEN`, `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD`. Confirm Marketplace listing, vendor and legal details before publishing.
Push a version tag to trigger the [release workflow](.github/workflows/release.yml):

```bash
git tag v1.2.3
git push origin v1.2.3
```

The workflow builds the plugin, signs it, publishes it to the [JetBrains Marketplace](https://plugins.jetbrains.com/), and creates a GitHub Release with the ZIP attached.

Required repository secrets: `PUBLISH_TOKEN`, `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD`.

## Disclaimer

Attention: The code in this repository is intended for experimental use only and is not fully tested, documented, or supported by SingleStore. Visit the SingleStore Forums to ask questions about this repository.
