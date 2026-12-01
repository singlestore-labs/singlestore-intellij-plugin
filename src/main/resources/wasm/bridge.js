(() => {
    const documents = new Map();
    const sqlPending = new Map();
    let sqlId = 0;
    let refreshing = false;
    let refreshId = 0;
    let activeRefreshId;
    let refreshTimer;
    let databaseEnabled = false;

    function checked(result) {
        if (result?.error || result?.success === false || result?.status === "error") {
            throw new Error(result.error || "WASM operation failed");
        }
        return result;
    }

    function syncDocument(document) {
        const previous = documents.get(document.uri);
        if (!previous) {
            checked(didOpen(document.uri, document.text, "sql", 1));
            documents.set(document.uri, { text: document.text, version: 1 });
        } else if (previous.text !== document.text) {
            const version = previous.version + 1;
            checked(didChange(document.uri, { baseVersion: previous.version, version, text: document.text }));
            documents.set(document.uri, { text: document.text, version });
        }
        return documents.get(document.uri).version;
    }

    window.singleStoreSqlResult = (id, result, error) => {
        const pending = sqlPending.get(id);
        if (!pending) return;
        sqlPending.delete(id);
        if (error) pending.reject(new Error(error));
        else pending.resolve(result);
    };

    const executor = {
        execute(request) {
            return new Promise((resolve, reject) => {
                const id = ++sqlId;
                sqlPending.set(id, { resolve, reject });
                window.singleStoreHostSql(JSON.stringify({ id, request, schemaRefreshId: activeRefreshId }));
            });
        }
    };

    async function refresh() {
        if (refreshing) return;
        refreshing = true;
        const id = ++refreshId;
        activeRefreshId = id;
        try {
            const result = checked(await refreshSchema());
            if (result.warning) window.singleStoreHostEvent(JSON.stringify({ warning: result.warning }));
            window.singleStoreHostEvent(JSON.stringify({ schemaRefreshed: id }));
        } catch (error) {
            window.singleStoreHostEvent(JSON.stringify({ schemaRefreshFailed: id, warning: `Schema refresh failed: ${error.message}` }));
            throw error;
        } finally {
            activeRefreshId = undefined;
            refreshing = false;
        }
    }

    function validateRefreshInterval(minutes) {
        if (![0, 1, 5, 10, 30].includes(minutes)) {
            throw new Error(`Unsupported schema refresh interval: ${minutes} minutes`);
        }
    }

    function setRefreshInterval(minutes) {
        validateRefreshInterval(minutes);
        if (refreshTimer !== undefined) {
            clearInterval(refreshTimer);
            refreshTimer = undefined;
        }
        if (databaseEnabled && minutes > 0) {
            refreshTimer = setInterval(
                () => { void refresh().catch(error => console.error("Schema refresh failed", error)); },
                minutes * 60 * 1000,
            );
        }
    }

    window.singleStoreRequest = async request => {
        try {
            let result;
            switch (request.method) {
                case "initialize":
                    validateRefreshInterval(request.schemaRefreshIntervalMinutes);
                    result = checked(await initServer(request.databaseEnabled ? executor : undefined));
                    if (result.warning) window.singleStoreHostEvent(JSON.stringify({ warning: result.warning }));
                    databaseEnabled = request.databaseEnabled;
                    setRefreshInterval(request.schemaRefreshIntervalMinutes);
                    if (databaseEnabled) {
                        void refresh().catch(error => console.error("Schema refresh failed", error));
                    }
                    result = { legend: getSemanticTokenLegend(), version: result.version };
                    break;
                case "complete": {
                    const version = syncDocument(request.document);
                    result = checked(completeDocument(request.document.uri, request.position, version));
                    break;
                }
                case "tokens": {
                    const version = syncDocument(request.document);
                    result = checked(semanticTokens(request.document.uri, version));
                    result.types = getSemanticTokenLegend().tokenTypes;
                    break;
                }
                case "close":
                    if (documents.delete(request.uri)) checked(didClose(request.uri));
                    result = {};
                    break;
                case "refreshSchema":
                    await refresh();
                    result = {};
                    break;
                case "setSchemaRefreshInterval":
                    setRefreshInterval(request.minutes);
                    result = {};
                    break;
                default:
                    throw new Error(`Unknown WASM request: ${request.method}`);
            }
            window.singleStoreHostEvent(JSON.stringify({ id: request.id, result }));
        } catch (error) {
            window.singleStoreHostEvent(JSON.stringify({ id: request.id, error: String(error) }));
        }
    };
})();
