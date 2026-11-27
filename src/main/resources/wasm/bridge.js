(() => {
    const documents = new Map();
    const sqlPending = new Map();
    let sqlId = 0;
    let refreshing = false;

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
                window.singleStoreHostSql(JSON.stringify({ id, request }));
            });
        }
    };

    async function refresh() {
        if (refreshing) return;
        refreshing = true;
        try {
            const result = checked(await refreshSchema());
            if (result.warning) window.singleStoreHostEvent(JSON.stringify({ warning: result.warning }));
            window.singleStoreHostEvent(JSON.stringify({ schemaRefreshed: true }));
        } catch (error) {
            window.singleStoreHostEvent(JSON.stringify({ warning: `Schema refresh failed: ${error.message}` }));
        } finally {
            refreshing = false;
        }
    }

    window.singleStoreRequest = async request => {
        try {
            let result;
            switch (request.method) {
                case "initialize":
                    result = checked(await initServer(request.databaseEnabled ? executor : undefined));
                    if (result.warning) window.singleStoreHostEvent(JSON.stringify({ warning: result.warning }));
                    if (request.databaseEnabled) {
                        void refresh();
                        setInterval(refresh, 5 * 60 * 1000);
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
                default:
                    throw new Error(`Unknown WASM request: ${request.method}`);
            }
            window.singleStoreHostEvent(JSON.stringify({ id: request.id, result }));
        } catch (error) {
            window.singleStoreHostEvent(JSON.stringify({ id: request.id, error: String(error) }));
        }
    };
})();
