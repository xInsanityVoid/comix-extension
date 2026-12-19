(siteApi, chapterId, pass, reject, progress = () => {}) => {
    const findChapter = siteApi((members, isGet) => {
        const member = members.find((member) => isGet(member.value));
        return member ? member.value.bind(member.owner) : null;
    });
    const isPages = (value) => value &&
        Array.isArray(value.items) &&
        value.items.length > 0 &&
        value.items.every((item) => item && typeof item.url === "string");

    const read = async () => {
        const get = await findChapter();
        // Only failed discovery can fall back to the reader route. Never repeat a failed GET.
        if (!get) return pass("null");
        progress();
        const result = await get(`/chapters/${chapterId}`, {});
        // The site's reader takes the pages either as an object or as a bare array
        const pages = [result, ...Object.values(result || {})]
            .map((value) => Array.isArray(value) ? { items: value } : value)
            .find(isPages);
        if (!pages) return reject("Chapter pages came back in a shape the extension doesn't recognise");
        pass(JSON.stringify(pages));
    };

    const start = () => read().catch((e) => {
        const status = e && e.response && e.response.status;
        reject(`Chapter pages failed: ${status ? `HTTP ${status}` : e && e.message || e}`);
    });
    if (document.readyState !== "loading") start();
    else document.addEventListener("DOMContentLoaded", start, { once: true });
}
