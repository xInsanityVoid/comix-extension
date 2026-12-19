const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');

const asset = fs.readFileSync(path.join(__dirname, '../src/en/comix/assets/skip_preview.js'), 'utf8');
const preview = '/api/v1/manga/20m22/chapters?page=1&limit=20&order%5Bnumber%5D=desc';
const refresh = '/api/v1/manga/20m22/chapters?page=1&limit=100&order%5Bcreated_at%5D=desc';

function setup(url = 'https://comix.li/title/20m22') {
    class XMLHttpRequest {
        open(method, target) { this.target = target; }
        send(body) { return [this.target, body]; }
        abort() { return 'cancelled'; }
    }
    const original = XMLHttpRequest.prototype.send;
    vm.runInNewContext(asset, { XMLHttpRequest, URL, location: new URL(url) });
    const xhr = new XMLHttpRequest();
    return {
        installed: original !== XMLHttpRequest.prototype.send,
        request(target, method = 'GET') {
            xhr.open(method, target);
            return xhr.send('body');
        },
    };
}

test('only the title preview is cancelled, even when the same XHR is reused', () => {
    for (const origin of ['https://comix.li', 'https://comix.ws']) {
        for (const title of ['20m22', '20m22/', '20m22-got-a-gallery-in-the-wild']) {
            const { request } = setup(origin + '/title/' + title);
            assert.equal(request(preview), 'cancelled');
            assert.deepEqual(request(refresh), [refresh, 'body']);
            assert.equal(request(origin + preview, 'get'), 'cancelled');
            assert.deepEqual(request(preview, 'POST'), [preview, 'body']);
        }
    }
});

test('pagination, other titles, reader requests and other origins still load', () => {
    const { request } = setup();
    for (const target of [
        preview.replace('page=1', 'page=2'),
        preview.replace('20m22', '20m222'),
        preview.replace('limit=20', 'limit=200'),
        'https://comix.li.example' + preview,
        'https://comix.ws' + preview,
        '/api/v1/chapters/12022529',
        '/api/v1/manga?limit=20&page=1',
        '/api/v1/manga/20m22/chapters',
    ]) {
        assert.deepEqual(request(target), [target, 'body']);
    }
});

test('browse and legacy reader navigations leave XHR unchanged', () => {
    for (const path of ['/browse', '/title/20m22/123-chapter-1', '/title/20m22-title/123-chapter-1', '/reader/20m22']) {
        assert.equal(setup('https://comix.li' + path).installed, false);
    }
});
