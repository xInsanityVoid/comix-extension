const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {test} = require('node:test');

const source = fs.readFileSync(
    __dirname + '/../src/en/comickreader/src/eu/kanade/tachiyomi/extension/en/comickreader/ComicK.kt',
    'utf8',
);
const script = source.split('private suspend fun catalogDocument')[1].split('"""')[1].replaceAll('$bridge', 'catalog');

function read(pre, body) {
    const messages = [];
    const document = {
        querySelector: selector => selector === 'pre' && pre != null ? {textContent: pre} : null,
        body: {textContent: body},
    };
    const window = {catalog: {post: payload => messages.push(payload)}};
    vm.runInNewContext(script, {document, window});
    assert.equal(messages.length, 1);
    return messages[0];
}

test('ComicK Latest reads grouped JSON in preformatted and plain documents', () => {
    const batch = JSON.stringify([{hid: 'chapter', md_comics: {hid: 'comic', title: 'Under Ninja'}}]);
    assert.equal(read('\n' + batch + '\n', 'browser controls'), batch);
    assert.equal(read(null, batch), batch);
    assert.equal(read('[]', ''), '[]');
});

test('ComicK detail documents still return the title and its metadata', () => {
    const details = JSON.stringify({comic: {hid: 'comic', title: 'Good/Bad Fortune'}});
    assert.equal(read(details, ''), details);
});

test('ComicK does not report a verification page as the end of Latest', () => {
    assert.equal(read(null, 'Please verify your browser'), '');
    assert.equal(read(null, ''), '');
});
