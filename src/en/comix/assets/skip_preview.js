// The hidden title page also asks for a 20-row preview. Stop it before it can
// reserve a chapter-list slot, including on hosts without native interception.
(() => {
    const mangaId = /^\/title\/([a-z0-9]+)(?:-[^/]+)?\/?$/i.exec(location.pathname)?.[1];
    if (!mangaId || typeof XMLHttpRequest === "undefined") return;
    const preview = new WeakSet();
    const { open, send } = XMLHttpRequest.prototype;
    XMLHttpRequest.prototype.open = function (method, url) {
        preview.delete(this);
        if (String(method).toUpperCase() === "GET") {
            try {
                const target = new URL(url, location.href);
                if (target.origin === location.origin &&
                    target.pathname === `/api/v1/manga/${mangaId}/chapters` &&
                    target.searchParams.get("page") === "1" &&
                    target.searchParams.get("limit") === "20") {
                    preview.add(this);
                }
            } catch (_) {}
        }
        return open.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
        if (preview.has(this)) return this.abort();
        return send.apply(this, arguments);
    };
})();
