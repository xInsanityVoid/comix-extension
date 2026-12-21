const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {test} = require('node:test');
const source = fs.readFileSync(`${__dirname}/../src/en/comix/assets/chapter_list.js`, 'utf8');
const comicK = fs.readFileSync(`${__dirname}/../src/en/comickreader/assets/chapter_list.js`, 'utf8');
async function read({
    script = source,
    verifyCoverage = false,
    readyState = 'complete',
    total = 243,
    known = [],
    failPage,
    status = 502,
    wrongTitle = false,
    wrongPage = false,
    noGet = false,
    maxPages = 1000,
    resume = null,
    clock = 1000,
    idOffset = 0,
} = {}) {
    let now = clock;
    const requests = [], delays = [], progress = [], checkpoints = [], events = [], pageNumbers = [];
    const context = vm.createContext({
        Date: { now: () => now },
        document: {
            readyState,
            querySelector(selector) {
                assert.equal(selector, 'script#initial-data', 'pagination must not depend on layout');
                return { textContent: JSON.stringify({ queries: { detail: { title: 'Test' } } }) };
            },
            addEventListener(event, callback, options) {
                assert.equal(event, 'DOMContentLoaded');
                assert.equal(options.once, true);
                events.push(event);
                queueMicrotask(callback);
            },
        },
        window: { addEventListener() { throw new Error('Do not wait for the full page load'); } },
        setTimeout(callback, delay) {
            delays.push(delay);
            now += delay;
            queueMicrotask(callback);
        },
        async get(url, { params }) {
            assert.equal(url, '/manga/abc/chapters');
            assert.equal(params.limit, 100);
            assert.equal(params.order.created_at, 'desc');
            assert.deepEqual(Object.keys(params.order), ['created_at']);
            requests.push(params.page);
            if (params.page === failPage) throw { response: { status } };
            const first = (params.page - 1) * params.limit;
            const items = Array.from({ length: Math.max(0, Math.min(params.limit, total - first)) }, (_, i) => {
                const id = idOffset + first + i + 1;
                return { id, number: first + i + 1, url: '/title/' + (wrongTitle ? 'wrong' : 'abc') + '-name/' + id + '-chapter-1' };
            });
            return { items, meta: { page: wrongPage ? params.page + 1 : params.page, lastPage: Math.max(1, Math.ceil(total / params.limit)), total } };
        },
        known,
        maxPages,
        progress: (state, page) => {
            if (state) checkpoints.push(JSON.parse(state));
            else {
                progress.push(now);
                pageNumbers.push(page);
            }
        },
        noGet,
        verifyCoverage,
        resume,
    });
    vm.runInContext(`
        const client = Object.freeze({
            get,
            read(url, config) { return this.get(url, config); },
        });
        const siteApi = select => async () => select(noGet ? [] : [
            { owner: client, value: client.read },
        ], value => value === client.read);
    `, context);
    const result = await new Promise(resolve => {
        context.pass = payload => resolve(JSON.parse(payload));
        vm.runInContext(`(${script})(siteApi,known,'abc','/title/abc-',maxPages,pass,progress,resume,verifyCoverage)`, context);
    });
    return { result, requests, delays, progress, checkpoints, events, pageNumbers };
}

const archive = Array.from({ length: 243 }, (_, i) => i + 1);
test('Comix verifies coverage without memo before reusing a restored list', async () => {
    const { result, requests } = await read({ known: archive.slice(4), verifyCoverage: true });
    assert.deepEqual(requests, [1]);
    assert.equal(result.complete, true);
    assert.equal(result.usedSaved, true);
    assert.deepEqual(result.chapters.map(c => c.id), archive.slice(0, 100));
});
test('Comix checks the entire archive when a restored list has an older gap', async () => {
    const { result, requests } = await read({ known: archive.filter(id => id !== 217), verifyCoverage: true });
    assert.deepEqual(requests, [1, 2, 3]);
    assert.equal(result.complete, true);
    assert.equal(result.usedSaved, false);
    assert.deepEqual(result.chapters.map(c => c.id), archive);
});
test('Comix uses the live short list when saved chapters have disappeared', async () => {
    const { result, requests } = await read({ total: 80, known: archive, verifyCoverage: true });
    assert.deepEqual(requests, [1]);
    assert.equal(result.complete, true);
    assert.equal(result.usedSaved, false);
    assert.deepEqual(result.chapters.map(c => c.id), archive.slice(0, 80));
});
for (const [name, script] of [['Comix', source], ['ComicK', comicK]]) {
    test(name + ' rechecks the first page and resumes a failed fourth page without duplicates', async () => {
        const options = { script, total: 421 };
        const failed = await read({ ...options, failPage: 4 });
        assert.equal(failed.result.complete, false);
        const resume = failed.checkpoints.at(-1);
        assert.equal(resume.nextPage, 4);
        assert.equal(resume.chapters.length, 300);
        const { result, requests } = await read({ ...options, clock: 30000, resume });
        assert.deepEqual(requests, [1, 4, 5]);
        assert.equal(result.complete, true);
        assert.equal(result.chapters.length, 421);
        assert.equal(new Set(result.chapters.map(c => c.id)).size, 421);
    });
}
test('ComicK stops after one page if the new groups and saved IDs cover the archive', async () => {
    const { result, requests } = await read({ script: comicK, known: archive.slice(4) });
    assert.deepEqual(requests, [1]);
    assert.equal(result.partial, true);
    assert.equal(result.complete, true);
    assert.deepEqual(result.chapters.slice(0, 4).map(c => c.id), [1, 2, 3, 4]);
});
test('ComicK looks beyond the first overlap for missing older translations', async () => {
    const { result, requests } = await read({ script: comicK, known: archive.filter(id => id !== 217) });
    assert.deepEqual(requests, [1, 2, 3]);
    assert.equal(result.partial, false);
    assert.deepEqual(result.chapters.map(c => c.id), archive);
});
test('ComicK rebuilds the list when a previously saved release was removed', async () => {
    const { result, requests } = await read({ script: comicK, known: archive, total: 242 });
    assert.deepEqual(requests, [1, 2, 3]);
    assert.equal(result.partial, false);
    assert.equal(result.chapters.length, 242);
});
test('ComicK reports failed archive checks without presenting a partial list as complete', async () => {
    const { result } = await read({ script: comicK, known: archive.slice(0, 20), failPage: 2 });
    assert.equal(result.complete, false);
    assert.match(result.error, /HTTP 502/);
});
test('timeout progress identifies the failed page separately from saved checkpoints', async () => {
    const { pageNumbers, checkpoints } = await read({ failPage: 3 });
    assert.deepEqual(pageNumbers, [1, 2, 3]);
    assert.deepEqual(checkpoints.map(state => state.nextPage), [2, 3]);
    const resume = checkpoints.at(-1);
    const resumed = await read({ resume, clock: resume.savedAt + 1000 });
    assert.deepEqual(resumed.pageNumbers, [1, 3]);
});
test('fetches all pages without layout or native input',async()=>{
  const {result,requests,delays,progress}=await read();
  assert.equal(result.complete,true);assert.equal(result.chapters.length,243);assert.deepEqual(requests,[1,2,3]);
  assert.equal(delays.length,2);assert.ok(delays.every(ms=>ms>=2500&&ms<=5000));assert.equal(progress.length,3);
  assert.equal(progress[0],1000,'the first request must have no artificial pause');
  assert.equal(result.queries.detail.title,'Test');
});
test('empty lists and lists up to 100 entries need only one request',async()=>{for(const total of [0,1,99,100]){const {result,requests}=await read({total});assert.equal(result.complete,true);assert.equal(result.chapters.length,total);assert.deepEqual(requests,[1]);}});
test('stops at a stored chapter',async()=>{const {result,requests}=await read({known:[1]});assert.equal(result.complete,true);assert.deepEqual(requests,[1]);});
test('35 new entries fit in one page even when known chapters arrive oldest first',async()=>{
  const known=Array.from({length:276},(_,i)=>311-i);
  const {result,requests}=await read({total:311,known});
  assert.equal(result.complete,true);assert.deepEqual(requests,[1]);assert.equal(result.chapters.length,100);
});

test('more than 100 new entries continue to a known chapter on page two',async()=>{
  const known=Array.from({length:176},(_,i)=>311-i);
  const {result,requests}=await read({total:311,known});
  assert.equal(result.complete,true);assert.deepEqual(requests,[1,2]);assert.equal(result.chapters.length,200);
});
test('keeps fetched entries and reports an incomplete list on failure',async()=>{const {result,requests}=await read({failPage:2});assert.equal(result.complete,false);assert.equal(result.chapters.length,100);assert.deepEqual(requests,[1,2]);assert.match(result.error,/HTTP 502/);});
test('rejects another title response',async()=>{const {result}=await read({wrongTitle:true});assert.equal(result.complete,false);assert.equal(result.chapters.length,0);assert.match(result.error,/shape/);});
test('does not mark a capped list complete',async()=>{const {result}=await read({maxPages:1});assert.equal(result.complete,false);assert.match(result.error,/100 of 243/);});


test('starts on DOM readiness while images and other load resources remain pending',async()=>{
  for(const readyState of ['loading','interactive']){
    const {result,events,requests}=await read({readyState,known:[1]});
    assert.equal(result.complete,true);assert.deepEqual(requests,[1]);
    assert.deepEqual(events,readyState==='loading'?['DOMContentLoaded']:[]);
  }
});

test('resumes a failed full fetch after checking the live first page',async()=>{
  const interrupted=await read({failPage:3});
  assert.equal(interrupted.result.complete,false);
  assert.deepEqual(interrupted.checkpoints.map(c=>c.nextPage),[2,3]);
  const resume=interrupted.checkpoints.at(-1);
  assert.equal(resume.chapters.length,200);
  assert.equal(resume.pageSize,100);
  const resumed=await read({resume,clock:20000});
  assert.equal(resumed.result.complete,true);
  assert.deepEqual(resumed.requests,[1,3]);
  assert.deepEqual(resumed.result.chapters.map(c=>c.id),Array.from({length:243},(_,i)=>i+1));
  assert.equal(resumed.checkpoints.at(-1).nextPage,4);
  assert.ok(resumed.checkpoints.at(-1).savedAt>resume.savedAt,'new progress renews the retry window');
});

test('recovers a completed response lost by the reader without extending its cache lifetime',async()=>{
  const initial=await read();
  const resume=initial.checkpoints.at(-1);
  const recovered=await read({resume,clock:20000});
  assert.equal(recovered.result.complete,true);
  assert.deepEqual(recovered.requests,[1]);
  assert.deepEqual(recovered.delays,[]);
  assert.deepEqual(recovered.result.chapters,initial.result.chapters);
  assert.equal(recovered.checkpoints.at(-1).savedAt,resume.savedAt);
});

test('rejects expired, future, mismatched and corrupt saved offsets',async()=>{
  const initial=await read({failPage:3});
  const original=initial.checkpoints.at(-1);
  const variants=[
    {...original,savedAt:-300000}, {...original,savedAt:30000},
    {...original,mangaId:'wrong'}, {...original,total:244}, {...original,lastPage:4},
    {...original,nextPage:3.5}, {...original,nextPage:99},
    {...original,chapters:original.chapters.slice(0,199)},
    {...original,chapters:[...original.chapters.slice(0,199),original.chapters[20]]},
    {...original,chapters:original.chapters.map((c,i)=>i===20?{...c,url:'/title/wrong/1'}:c)},
  ];
  for(const resume of variants){
    const fetched=await read({resume,clock:20000});
    assert.equal(fetched.result.complete,true);
    assert.deepEqual(fetched.requests,[1,2,3]);
    assert.equal(fetched.result.chapters.length,243);
  }
});

test('new uploads with unchanged total invalidate cached page offsets',async()=>{
  const initial=await read({failPage:3});
  const fetched=await read({resume:initial.checkpoints.at(-1),clock:20000,idOffset:100});
  assert.equal(fetched.result.complete,true);
  assert.deepEqual(fetched.requests,[1,2,3]);
  assert.deepEqual(fetched.result.chapters.map(c=>c.id),Array.from({length:243},(_,i)=>i+101));
});

test('saved progress without a matching page size is re-fetched from the start',async()=>{
  const initial=await read({failPage:3});
  for(const pageSize of [undefined,20,50]){
    const resume={...initial.checkpoints.at(-1),pageSize};
    const fetched=await read({resume,clock:20000});
    assert.equal(fetched.result.complete,true);
    assert.deepEqual(fetched.requests,[1,2,3]);
    assert.equal(new Set(fetched.result.chapters.map(c=>c.id)).size,243);
  }
});

test('exact page boundaries do not request an extra empty page',async()=>{
  const fetched=await read({total:300});
  assert.equal(fetched.result.complete,true);
  assert.deepEqual(fetched.requests,[1,2,3]);
  assert.equal(fetched.result.chapters.length,300);
});

test('a resumed fetch that fails again preserves progress without claiming completion',async()=>{
  const initial=await read({total:500,failPage:3});
  const fetched=await read({total:500,resume:initial.checkpoints.at(-1),clock:20000,failPage:5});
  assert.equal(fetched.result.complete,false);
  assert.deepEqual(fetched.requests,[1,3,4,5]);
  assert.equal(fetched.checkpoints.at(-1).chapters.length,400);
  assert.equal(fetched.checkpoints.at(-1).nextPage,5);
});

test('stored-chapter checks ignore full-fetch cache and do not replace it',async()=>{
  const initial=await read();
  const fetched=await read({resume:initial.checkpoints.at(-1),clock:20000,known:[122]});
  assert.equal(fetched.result.complete,true);
  assert.deepEqual(fetched.requests,[1,2]);
  assert.deepEqual(fetched.checkpoints,[]);
});

test('a missing request client issues no network request', async () => {
    const { result, requests } = await read({ noGet: true });
    assert.equal(result.complete, false);
    assert.match(result.error, /chapter request client/);
    assert.deepEqual(requests, []);
});

test('a stale page cannot contain a known chapter and finish the refresh', async () => {
    const { result, requests } = await read({ known: [1], wrongPage: true });
    assert.equal(result.complete, false);
    assert.equal(result.chapters.length, 0);
    assert.deepEqual(requests, [1]);
});

test('an HTTP 403 stops paging and tells the reader to verify through WebView', async () => {
    const { result, requests, checkpoints } = await read({ failPage: 2, status: 403 });
    assert.equal(result.complete, false);
    assert.match(result.error, /HTTP 403.*WebView/);
    assert.deepEqual(requests, [1, 2]);
    assert.equal(checkpoints.at(-1).nextPage, 2);
});
