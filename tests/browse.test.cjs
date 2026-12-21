const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');

const sourcePath = process.env.COMIX_SOURCE_PATH || path.join(
    __dirname, '../src/en/comix/src/eu/kanade/tachiyomi/extension/en/comix/Comix.kt',
);
const source = fs.readFileSync(sourcePath, 'utf8');
const browse = source.split('private suspend fun getMangaListFromBrowse')[1].split('"""')[1];
const keyword = 'Got a Gallery in the Wild';
const url = '/api/v1/manga?keyword=' + encodeURIComponent(keyword);
const search = 'https://comix.li/browse?q=' + encodeURIComponent(keyword);
const latest = 'https://comix.li/browse?sort=chapter_updated_at:desc&page=1&types=manhwa&content_rating=safe,suggestive';
const latestApi = '/api/v1/manga?order[chapter_updated_at]=desc&page=1&types[]=manhwa&content_rating[]=suggestive&content_rating[]=safe';
const buildScript = expected => browse.replaceAll('$passPayloadName', 'capturePayload')
    .replaceAll('$expectedUrl', () => JSON.stringify(expected));

function captureResponse({
    expected = search,
    responseUrl = url,
    meta,
    lateBridge = false,
    queries,
    unrelated = false,
    contentType = 'application/json; charset=utf-8',
    status = 200,
    items = [],
} = {}) {
    const payloads = [];
    const response = new TextEncoder().encode(JSON.stringify({ result: { items, meta } })).buffer;
    class XMLHttpRequest {
        responseType = 'arraybuffer';
        getResponseHeader() { return contentType; }
        get responseText() { throw new Error('responseText is invalid in arraybuffer mode'); }
        open() {}
        addEventListener(event, listener) {
            assert.equal(event, 'load');
            this.onLoad = listener;
        }
        send() {
            this.status = status;
            this.response = response;
            this.onLoad?.();
        }
    }
    const context = vm.createContext({
        XMLHttpRequest,
        URL,
        TextDecoder,
        document: { querySelector: () => queries ? {textContent: JSON.stringify({queries})} : null },
        window: {
            location: { origin: 'https://comix.li' },
            capturePayload: lateBridge ? undefined : value => payloads.push(JSON.parse(value)),
        },
    });
    const script = buildScript(expected);
    vm.runInContext(script, context);
    if (unrelated) vm.runInContext('JSON.parse(\'{"items":[{"title":"Wrong"}]}\')', context);
    const xhr = new XMLHttpRequest();
    xhr.open('GET', responseUrl);
    xhr.send();
    if (lateBridge) context.window.capturePayload = value => payloads.push(JSON.parse(value));
    vm.runInContext(script, context);
    vm.runInContext(script, context);
    return payloads;
}

test('captures browse JSON from an arraybuffer, including Unicode and empty results', () => {
    for (const items of [[], [{ title: 'Café in the Wild' }]]) {
        assert.deepEqual(captureResponse({ items }), [{ result: { items } }]);
    }
});

test('ignores non-JSON, failed and unrelated browse responses', () => {
    for (const options of [
        { contentType: 'application/octet-stream' },
        { status: 403 },
        { responseUrl: '/api/v1/manga?keyword=another' },
        { responseUrl: '/api/v1/manga/other?keyword=' + encodeURIComponent(keyword) },
    ]) {
        assert.deepEqual(captureResponse(options), []);
    }
});

test('Latest accepts only the requested order, page, type and rating', () => {
    const items = [{ title: 'The Druid Genius Is Too Strong' }];
    for (const responseUrl of [
        latestApi.replace('chapter_updated_at', 'score'),
        latestApi.replace('desc', 'asc'),
        latestApi.replace('page=1', 'page=2'),
        latestApi.replace('&types[]=manhwa', ''),
        latestApi.replace('manhwa', 'manga'),
        latestApi.replace('&content_rating[]=safe', ''),
        latestApi + '&keyword=test',
        latestApi + '&scope=hot',
        latestApi + '&genres_ex[]=6',
        'https://example.org' + latestApi,
    ]) {
        assert.deepEqual(captureResponse({ expected: latest, responseUrl, items }), [], responseUrl);
    }
    assert.deepEqual(captureResponse({ expected: latest, responseUrl: latestApi, meta: {page: 3}, items }), []);
    assert.deepEqual(captureResponse({ expected: latest, responseUrl: latestApi, items }), [{result: {items}}]);
});

test('a response before bridge initialization is delivered exactly once when the bridge appears', () => {
    const items = [{ title: 'This Is My Home' }];
    assert.deepEqual(captureResponse({
        expected: latest, responseUrl: latestApi, items, lateBridge: true,
    }), [{ result: { items } }]);
});

test('unrelated JSON, collections and homepage queries never win the Latest request', () => {
    const items = [{ title: 'The Garden of Plantus' }];
    const queries = {
        other: {},
        empty: { items: [] },
        ['["manga","list",{"scope":"hot","order":{"chapter_updated_at":"desc"},"page":1,"types":["manhwa"],"content_rating":["safe","suggestive"]}]']: {items: [{title: 'Hot'}]},
        ['["manga","list",{"order":{"score":"desc"},"page":1}]']: {items: [{title: 'Popular'}]},
        ['["manga","list",{"order":{"chapter_updated_at":"desc"},"page":2}]']: {items: [{title: 'Page two'}]},
    };
    assert.deepEqual(captureResponse({
        expected: latest, responseUrl: latestApi, queries, unrelated: true, items,
    }), [{ result: { items } }]);
});

test('server-rendered collections must have the matching manga list query', () => {
    const items = [{title: 'Fresh'}];
    const query = ['manga', 'list', {
        page: 1, order: {chapter_updated_at: 'desc'}, types: ['manhwa'], content_rating: ['safe', 'suggestive'],
    }];
    const queries = {other: {items: []}, [JSON.stringify(query)]: {items}};
    assert.deepEqual(captureResponse({
        expected: latest, responseUrl: latestApi, queries, items: [{title: 'Late'}],
    }), [{ result: { items } }]);
});
