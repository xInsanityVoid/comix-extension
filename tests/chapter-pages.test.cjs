const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');

const source = fs.readFileSync(path.join(__dirname, '../src/en/comix/assets/chapter_pages.js'), 'utf8');
const items = [{ url: 'https://a.example/1', s: 1 }, { url: 'https://b.example/2' }];
const pages = { items, alt: ['one.example', 'two.example'], alt2: 'backup.example', alt_node: 'n2' };

async function read({ readyState = 'complete', result = pages, noGet, discoveryError, requestError } = {}) {
    const events = [];
    const context = vm.createContext({
        document: {
            readyState,
            addEventListener(event, callback, options) {
                assert.equal(event, 'DOMContentLoaded');
                assert.equal(options.once, true);
                queueMicrotask(() => {
                    events.push(event);
                    callback();
                });
            },
        },
        window: { addEventListener() { assert.fail('Reader must not wait for window.load'); } },
    });
    const client = Object.freeze({
        async get(url, config) {
            assert.equal(this, client);
            assert.deepEqual(Object.keys(config), []);
            events.push(url);
            if (requestError) throw requestError;
            return result;
        },
    });
    const siteApi = select => async () => {
        events.push('discover');
        if (discoveryError) throw discoveryError;
        const members = [{ value: () => assert.fail('Unrelated client method called') }];
        if (!noGet) members.push({ owner: client, value: client.get });
        return select(members, value => value === client.get);
    };
    const run = vm.runInContext(`(${source})`, context);
    run(siteApi, 12022529, payload => events.push({ payload }), error => events.push({ error }), () => events.push('progress'));
    // The mock only queues microtasks. Collect all callbacks so duplicate completions fail too.
    await new Promise(setImmediate);
    return events;
}

const request = ['discover', 'progress', '/chapters/12022529'];

test('reader starts at DOMContentLoaded, binds the GET once and preserves alternate image hosts', async () => {
    for (const readyState of ['loading', 'interactive', 'complete']) {
        const before = readyState === 'loading' ? ['DOMContentLoaded'] : [];
        assert.deepEqual(await read({ readyState }), [...before, ...request, { payload: JSON.stringify(pages) }]);
    }
});

test('reader preserves nested page metadata and wraps bare item arrays', async () => {
    for (const result of [items, { pages: items }, { pages }]) {
        const expected = result.pages === pages ? pages : { items };
        assert.deepEqual(await read({ result }), [...request, { payload: JSON.stringify(expected) }]);
    }
});

test('only a missing GET returns the literal null sentinel for the original reader route', async () => {
    assert.deepEqual(await read({ noGet: true }), ['discover', { payload: 'null' }]);
    assert.deepEqual(await read({ discoveryError: new Error('client failed') }), [
        'discover', { error: 'Chapter pages failed: client failed' },
    ]);
});

test('reader rejects empty and malformed pages without asking for another request', async () => {
    for (const result of [null, [], { items: [] }, { items: [items[0], { url: 5 }] }]) {
        assert.deepEqual(await read({ result }), [
            ...request, { error: "Chapter pages came back in a shape the extension doesn't recognise" },
        ]);
    }
});

test('HTTP and network failures reject once without a retry or reader fallback', async () => {
    for (const status of [403, 503]) {
        assert.deepEqual(await read({ requestError: { response: { status } } }), [
            ...request, { error: 'Chapter pages failed: HTTP ' + status },
        ]);
    }
    assert.deepEqual(await read({ requestError: new Error('offline') }), [
        ...request, { error: 'Chapter pages failed: offline' },
    ]);
});
