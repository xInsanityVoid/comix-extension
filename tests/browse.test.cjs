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
const script = browse.replaceAll('$passPayloadName', 'capturePayload')
    .replaceAll('$expectedKeyword', JSON.stringify(keyword));

function captureResponse({
    responseUrl = url,
    contentType = 'application/json; charset=utf-8',
    status = 200,
    items = [],
} = {}) {
    const payloads = [];
    const response = new TextEncoder().encode(JSON.stringify({ result: { items } })).buffer;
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
            this.onLoad();
        }
    }
    const context = vm.createContext({
        XMLHttpRequest,
        URL,
        TextDecoder,
        document: { querySelector: () => null },
        window: {
            location: { origin: 'https://comix.li' },
            capturePayload: value => payloads.push(JSON.parse(value)),
        },
    });
    vm.runInContext(script, context);
    const xhr = new XMLHttpRequest();
    xhr.open('GET', responseUrl);
    xhr.send();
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
