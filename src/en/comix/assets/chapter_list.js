// Read chapter lists using the same site GET client as the chapter reader.
(siteApi, knownIds, mangaId, chapterPath, maxPages, pass, progress = () => {}, resume = null, verifyCoverage = false) => {
    const PAGE_SIZE = 100;
    const known = new Set(knownIds);
    const chapters = [];
    const isChapter = (item) => item &&
        typeof item.id === "number" &&
        typeof item.number === "number" &&
        typeof item.url === "string" &&
        item.url.includes(chapterPath);
    const findGet = siteApi((members, isGet) => {
        const member = members.find((member) => isGet(member.value));
        return member ? member.value.bind(member.owner) : null;
    });
    // The detail lives in the same document, so the caller reads the manga from this one load
    const queries = () => {
        try { return JSON.parse(document.querySelector("script#initial-data")?.textContent || "null")?.queries || null; }
        catch (e) { return null; }
    };
    const finish = (complete, error, usedSaved = false) => pass(JSON.stringify({ chapters, complete, error, usedSaved, queries: queries() }));
    const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
    let requested = false;
    const readPage = async (get, page) => {
        // Keep pacing in JavaScript too: not every host intercepts WebView requests.
        if (requested) await sleep(2500 + Math.random() * 2500);
        requested = true;
        progress(null, page);
        let result;
        try {
            result = await get(`/manga/${encodeURIComponent(mangaId)}/chapters`, {
                params: { page, limit: PAGE_SIZE, order: { created_at: "desc" } },
            });
        } catch (error) {
            const status = error?.response?.status;
            if (status === 403) {
                throw new Error("Comix returned HTTP 403. Open the title in WebView, complete any verification, and retry.");
            }
            throw new Error(`Chapter page ${page} failed: ${status ? `HTTP ${status}` : error?.message || error}`);
        }
        const items = result?.items;
        const meta = result?.meta;
        if (!Array.isArray(items) || !items.every(isChapter) || !meta ||
            meta.page !== page || !Number.isInteger(meta.lastPage) || !Number.isInteger(meta.total)) {
            throw new Error(`Chapter page ${page} came back in a shape the extension doesn't recognise`);
        }
        return result;
    };

    const walk = async () => {
        const get = await findGet();
        if (!get) return finish(false, "Could not load the site's chapter request client");
        const ids = new Set();
        let meta;
        let removed = false;
        const add = (result) => {
            chapters.push(...result.items);
            result.items.forEach((item) => ids.add(item.id));
            if (meta && result.meta.total < meta.total) removed = true;
            meta = result.meta;
        };
        const first = await readPage(get, 1);
        add(first);
        if (verifyCoverage) {
            // Without the saved settings marker an overlap alone is insufficient.
            if (ids.size < meta.total && first.items.some(item => known.has(item.id)) &&
                new Set([...known, ...ids]).size === meta.total) return finish(true, null, true);
            known.clear();
        }
        if (first.items.some((item) => known.has(item.id))) return finish(true);

        // A reader can cancel the request before its full walk completes. Recheck page one before
        // resuming: a changed head or total invalidates the old page offsets and requires a restart.
        const now = Date.now();
        const canResume = known.size === 0 && resume && resume.mangaId === mangaId &&
            resume.pageSize === PAGE_SIZE &&
            Number.isFinite(resume.savedAt) && now >= resume.savedAt && now - resume.savedAt < 300000 &&
            resume.total === meta.total && resume.lastPage === meta.lastPage &&
            Number.isInteger(resume.nextPage) && resume.nextPage >= 2 && resume.nextPage <= meta.lastPage + 1 &&
            Array.isArray(resume.chapters) && resume.chapters.every(isChapter) &&
            resume.chapters.length === Math.min((resume.nextPage - 1) * PAGE_SIZE, meta.total) &&
            new Set(resume.chapters.map((item) => item.id)).size === resume.chapters.length &&
            first.items.every((item, index) => resume.chapters[index]?.id === item.id);
        let nextPage = 2;
        if (canResume) {
            chapters.push(...resume.chapters.slice(first.items.length));
            chapters.forEach((item) => ids.add(item.id));
            nextPage = resume.nextPage;
        }
        let savedAt = canResume ? resume.savedAt : now;
        const save = (nextPage) => {
            if (known.size === 0) progress(JSON.stringify({
                mangaId, pageSize: PAGE_SIZE, savedAt, total: meta.total, lastPage: meta.lastPage, nextPage, chapters,
            }));
        };
        save(nextPage);
        for (let page = nextPage; page <= Math.min(meta.lastPage, maxPages); page++) {
            const result = await readPage(get, page);
            add(result);
            if (result.items.some((item) => known.has(item.id))) return finish(true);
            // Only new progress refreshes the expiry; repeatedly reusing a complete list does not.
            savedAt = Date.now();
            save(page + 1);
        }
        // Chapters uploaded during the walk, from the top of the list
        for (let page = 1; ids.size < meta.total && page <= Math.min(meta.lastPage, maxPages); page++) {
            const result = await readPage(get, page);
            const overlaps = result.items.some((item) => ids.has(item.id));
            add(result);
            if (overlaps) break;
        }
        // A chapter removed during the walk moves the rest up a page boundary, skipping one
        if (removed) return finish(false, "Chapters were removed on the site during the refresh");
        if (ids.size !== meta.total) return finish(false, `Got ${ids.size} of ${meta.total} chapters`);
        return finish(true);
    };

    const start = () => walk().catch((e) => finish(false, e && e.message || String(e)));
    // Images, ads and other subresources can hold up load long after the API is ready.
    if (document.readyState !== "loading") start();
    else document.addEventListener("DOMContentLoaded", start, { once: true });
}
