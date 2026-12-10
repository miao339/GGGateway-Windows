import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)?.[1];
assert.ok(script);
const start = script.indexOf('    const liveProgress =');
const end = script.indexOf('    function saveText(', start);
assert.ok(start >= 0 && end > start);
const source = script.slice(start, end);

function fixture() {
  const ids = new Map(); const calls = []; const copied = []; const saved = [];
  const timers = new Map(); let nextTimer = 0; let now = 50_000;
  const schedule = (callback, delay, interval = false) => { const id = ++nextTimer; timers.set(id, { callback, delay, interval }); return id; };
  function element(tag = 'div') {
    return { tag, children: [], dataset: {}, attributes: {}, handlers: {}, hidden: false, disabled: false, isConnected: true,
      append(...items) { for (const item of items) item.parent = this; this.children.push(...items); },
      replaceChildren(...items) { for (const item of this.children) item.parent = null; this.children = []; this.append(...items); },
      insertBefore(item, before) { item.parent = this; this.children.splice(this.children.indexOf(before), 0, item); },
      remove() { if (this.parent) this.parent.children.splice(this.parent.children.indexOf(this), 1); this.parent = null; },
      setAttribute(key, value) { this.attributes[key] = value; },
      addEventListener(type, callback) { this.handlers[type] = callback; },
      classList: { toggle() {} },
      showModal() { this.open = true; },
      close() { this.open = false; this.handlers.close?.(); },
      querySelectorAll(selector) {
        const found = [];
        const scan = (item) => {
          if (selector === '[data-progress-start]' && item.dataset.progressStart !== undefined) found.push(item);
          for (const child of item.children) scan(child);
        };
        for (const child of this.children) scan(child);
        return found;
      },
      focus() {},
      set id(value) { this._id = value; ids.set(value, this); }, get id() { return this._id; },
    };
  }
  const $ = (id) => { if (!ids.has(id)) { const item = element(); item.id = id; } return ids.get(id); };
  const state = { rows: [], selectedId: null, detail: null, detailSequence: 0, view: 'text', page: 1, totalPages: 1, totalRecords: 0, listBusy: false, automaticResults: null, recordsVersion: null, clearBusy: false, replayBusy: false, replayRevision: 0 };
  let reply = () => ({ records: [], page: 1, totalPages: 1, total: 0, storageBytes: 0 });
  const document = { hidden: false, querySelectorAll: (selector) => selector === '[data-view]' ? [...ids.values()].filter((el) => el.dataset.view) : [] };
  const context = vm.createContext({ $, state, Object, Number, String, Math, encodeURIComponent, AbortController,
    Date: { now: () => now },
    setTimeout: (callback, delay) => schedule(callback, delay), clearTimeout: (id) => timers.delete(id),
    setInterval: (callback, delay) => schedule(callback, delay, true), clearInterval: (id) => timers.delete(id),
    node(tag, className, text) { const item = element(tag); item.className = className; item.textContent = text; return item; },
    viewNames: { text: '正文', thought: '原生思考', tools: '工具原生 JSON', native: '原始响应', export: '完整 JSON' },
    document, window: { confirm: () => true },
    count: (n) => String(n), dateLabel: (value) => value, statusLabel: (row) => row.complete ? '完整' : '失败',
    showMessage: () => {}, errorAt: () => {}, copyText: (value) => copied.push(value), saveText: (...args) => saved.push(args),
    api: async (path, options) => { calls.push({ path, options }); return reply(path, options); },
  });
  vm.runInContext(source, context);
  return { $, state, calls, context, copied, saved, document, timers, reply(fn) { reply = fn; },
    advance(ms) { now += ms; for (const timer of [...timers.values()]) if (timer.interval) timer.callback(); },
    online() { return vm.runInContext('liveProgress.online', context); },
  };
}
const row = (id) => ({ id: String(id), model: 'pg-synthetic-model', complete: true, replayable: true, textChars: 3, thoughtChars: 0, toolCalls: 0 });
const text = (item) => [item.textContent || '', ...item.children.map(text)].filter(Boolean).join(' ');

test('management script parses and the separate reader panel is removed', () => {
  new vm.Script(script);
  assert.ok(!html.includes('选一条记录，查看完整内容'));
  assert.ok(!html.includes('id="readerEmpty"'));
});
test('observed, average and unknown rates remain distinguishable without inventing a rate', () => {
  const f = fixture();
  const observed = f.context.rateIndicator({ tokensPerSecond: 16.25, rateKind: 'observed', totalTokens: 5158 });
  assert.equal(observed.children[0].textContent, '16.3 Token/s');
  assert.equal(observed.children[2].textContent, '总 Token 5158');
  assert.equal(observed.children[1].attributes['aria-hidden'], 'true');
  assert.match(observed.children[0].title, /两次 Token 计数/);
  const average = f.context.rateIndicator({ tokensPerSecond: 8, rateKind: 'average' });
  assert.equal(average.children[0].textContent, '平均 8.0 Token/s');
  assert.equal(average.children[2].textContent, '总 Token —');
  assert.equal(f.context.rateIndicator({ totalTokens: 0 }).children[2].textContent, '总 Token 0');
  assert.match(average.children[0].title, /本次请求总耗时/);
  for (const invalid of [undefined, null, -5, NaN, Infinity, '12']) {
    const unknown = f.context.rateIndicator({ tokensPerSecond: invalid });
    assert.equal(unknown.children[0].textContent, '— Token/s');
    assert.doesNotMatch(unknown.children[0].className, /measured/);
  }
});
test('saved rows show measured duration beside completion and separate hidden thoughts from visible text', () => {
  const f = fixture();
  f.state.rows = [{ ...row(1), durationMs: 12_340, tokensPerSecond: 42.56, rateKind: 'observed', thoughtTokens: 77 }];
  f.context.renderRows();
  const button = f.$('recordList').children[0].children[0].children[0];
  assert.equal(button.children[1].children[0].textContent, '42.6 Token/s');
  const final = button.children[2].children[0];
  assert.deepEqual(final.children.map((child) => child.textContent), ['12.3 秒', '完整']);
  assert.match(text(button), /思考 77 Token（未收到文本）/);
  assert.equal(f.context.thinkingLabel({ thoughtChars: 4, thoughtTokens: 7 }, true), '原生思考 4 字 / 7 Token');
  assert.equal(f.context.thinkingLabel({ thoughtChars: 0 }, true), '');
  f.state.rows = [row(2)]; f.context.renderRows();
  const old = text(f.$('recordList'));
  assert.match(old, /— Token\/s/);
  assert.doesNotMatch(old, /0\.0 秒|思考 0/);
});
test('live rows show first-output progress and elapsed time while excluding already saved records', () => {
  const f = fixture(); f.state.rows = [row(1)];
  f.context.renderProgress([
    { id: '1', model: 'saved-model', phase: 'saving' },
    { id: '2', model: 'waiting-model', phase: 'waiting', startedAt: 45_000 },
    { id: '3', model: 'generating-model', phase: 'generating', startedAt: 40_000, firstOutputMs: 800, thoughtTokens: 20 },
    { id: '4', model: 'saving-model', phase: 'saving', startedAt: 30_000, durationMs: 11_000 },
  ]);
  assert.equal(f.$('progressPanel').hidden, false);
  assert.equal(f.$('progressRows').children.length, 3);
  assert.doesNotMatch(text(f.$('progressRows')), /saved-model/);
  const [waiting, generating, saving] = f.$('progressRows').children;
  assert.match(text(waiting), /等待首字/); assert.match(text(waiting), /已用 5\.0 秒/);
  assert.match(text(generating), /首字 0\.8 秒/); assert.match(text(generating), /生成中/);
  assert.match(text(generating), /思考 20 Token/); assert.doesNotMatch(text(generating), /未收到文本/);
  assert.match(text(saving), /耗时 11\.0 秒/); assert.match(text(saving), /保存中/);
  f.advance(1000);
  assert.match(text(waiting), /已用 6\.0 秒/);
  assert.match(text(saving), /耗时 11\.0 秒/);
  f.context.stopProgress();
  assert.equal(f.$('progressPanel').hidden, true);
  assert.equal(f.timers.size, 0);
});
test('one progress watcher reuses the cursor and stopping it aborts only the local pending read', async () => {
  const f = fixture();
  let requested;
  const nextRequest = new Promise((resolve) => { requested = resolve; });
  f.reply((path, options) => {
    if (path === '/__ggw/progress') return { cursor: 'synthetic-cursor', recordsVersion: null, active: 1,
      requests: [{ id: 'live', model: 'synthetic-model', startedAt: 45_000, phase: 'waiting' }] };
    assert.equal(path, '/__ggw/progress?after=synthetic-cursor');
    return new Promise((_resolve, reject) => {
      options.signal.addEventListener('abort', () => reject(Object.assign(new Error('stopped'), { name: 'AbortError' })), { once: true });
      requested();
    });
  });
  const watching = f.context.watchProgress();
  await nextRequest;
  assert.equal(f.online(), true);
  assert.equal(f.$('activeCount').textContent, '1');
  await f.context.watchProgress();
  assert.equal(f.calls.length, 2);
  f.context.stopProgress(); await watching;
  assert.equal(f.calls[1].options.signal.aborted, true);
  assert.equal(f.online(), false);
  assert.equal(f.$('progressPanel').hidden, true);
  assert.equal(f.timers.size, 0);
  f.document.hidden = true;
  await f.context.watchProgress();
  assert.equal(f.calls.length, 2);
});
test('a late progress reply after page exit cannot restore stale rows or queue a retry', async () => {
  const f = fixture(); let finish;
  f.reply(() => new Promise((resolve) => { finish = resolve; }));
  const watching = f.context.watchProgress();
  f.document.hidden = true; f.context.stopProgress();
  finish({ cursor: 'late', recordsVersion: null, active: 1, requests: [{ id: 'late', model: 'late-model', phase: 'generating' }] });
  await watching;
  assert.equal(f.$('progressPanel').hidden, true);
  assert.equal(f.online(), false);
  assert.equal(f.timers.size, 0);
});
test('a page never renders more than ten records and each has a separate replay action', () => {
  const f = fixture(); f.state.rows = Array.from({ length: 12 }, (_, i) => row(i)); f.state.totalRecords = 12; f.state.totalPages = 2; f.context.renderRows();
  assert.equal(f.$('recordList').children.length, 10);
  const entry = f.$('recordList').children[0]; assert.equal(entry.tag, 'article');
  assert.equal(entry.children[0].children[0].attributes['aria-expanded'], 'false');
  assert.equal(entry.children[0].children[1].textContent, '回放');
});
test('record, progress and waiting labels keep the stream mode and leave stored model IDs intact', () => {
  const f = fixture();
  for (const [raw, expected] of [
    ['models/pg-gemini-4-high', 'gemini-4-high'],
    ['假流式-pg-gemini-4-high', '假流式-gemini-4-high'],
    ['假流式-gemini-4-low', '假流式-gemini-4-low'],
    ['gemini-4-low', 'gemini-4-low'],
  ]) {
    f.state.rows = [{ ...row(1), model: raw }]; f.context.renderRows();
    assert.equal(f.$('recordList').children[0].children[0].children[0].children[0].children[0].textContent, expected);
    f.context.renderProgress([{ id: 'active', model: raw }]);
    assert.equal(f.$('progressRows').children[0].children[0].children[0].textContent, expected);
    f.context.renderReplayStatus({ state: 'armed', model: raw, kinds: ['tools'] });
    assert.equal(f.$('armedReplayModel').textContent, '等待 ' + expected + ' 的下一次请求 · 工具原生 JSON');
    assert.equal(f.state.rows[0].model, raw);
  }
});
test('details expand directly below their own row and clicking again collapses them', async () => {
  const f = fixture(); f.state.rows = [row(1), row(2)];
  f.reply(() => ({ ...row(1), native: {}, views: { text: 'synthetic response' } }));
  await f.context.loadDetail('1');
  assert.equal(f.$('recordList').children[0].children[1].className, 'record-body');
  assert.equal(f.$('recordList').children[1].children.length, 1);
  assert.equal(f.$('readerDetail').hidden, false); assert.equal(f.$('resultContent').textContent, 'synthetic response');
  await f.context.loadDetail('1'); assert.equal(f.state.selectedId, null); assert.equal(f.calls.length, 1);
});
test('Google original error appears in red above the local yellow supplement', async () => {
  const f = fixture(); f.state.rows = [row(1)];
  f.reply(() => ({ ...row(1), complete: false, warning: 'synthetic local supplement',
    googleError: { httpStatus: 403, status: 'PERMISSION_DENIED', message: 'synthetic original Google text', source: 'current' },
    native: {}, views: { text: '' } }));
  await f.context.loadDetail('1');
  assert.equal(f.$('resultGoogleError').hidden, false);
  assert.match(f.$('resultGoogleError').textContent, /HTTP 403 · PERMISSION_DENIED/);
  assert.match(f.$('resultGoogleError').textContent, /synthetic original Google text/);
  assert.equal(f.$('resultWarning').textContent, '这是未完成记录，可能只包含残片，不能完整取回。\nsynthetic local supplement');
});
test('the reader sends only checked content from its current record regardless of the view', async () => {
  const f = fixture(); f.state.rows = [row(1), row(2)];
  f.reply((path) => path.endsWith('/arm')
    ? { state: 'armed', model: 'pg-synthetic-model' }
    : { ...row(path.split('/').at(-1)), native: {}, views: { text: 'response', thought: 'thought', tools: [{ functionCall: {} }] } });
  await f.context.loadDetail('1');
  const previousButton = f.$('replayDetail');
  assert.equal(previousButton.disabled, false);
  assert.equal(previousButton.textContent, '回放选中');
  const actions = f.$('readerDetail').children.find((item) => item.className === 'reader-tools').children[1];
  assert.deepEqual(actions.children.map((button) => button.textContent), ['复制', '保存文件']);
  assert.equal(f.$('readerDetail').children.find((item) => item.className === 'reader-replay').children[1], previousButton);
  await f.context.loadDetail('2');
  for (const kind of ['text', 'thought', 'tools']) {
    const input = f.$('replay-' + kind);
    assert.equal(input.checked, true); input.checked = false; input.handlers.change();
  }
  assert.equal(f.$('replayDetail').disabled, true);
  await f.$('replayDetail').handlers.click();
  for (const kind of ['tools', 'text']) {
    const input = f.$('replay-' + kind); input.checked = true; input.handlers.change();
  }
  f.$('tab-thought').handlers.click();
  assert.equal(f.state.view, 'thought');
  await previousButton.handlers.click();
  await f.$('replayDetail').handlers.click();
  assert.deepEqual(f.calls.map((call) => call.path), ['/__ggw/results/1', '/__ggw/results/2', '/__ggw/replay/arm']);
  assert.equal(f.calls[2].options.method, 'POST');
  assert.equal(f.calls[2].options.body.resultId, '2');
  assert.deepEqual(Array.from(f.calls[2].options.body.kinds).sort(), ['text', 'tools']);
});
test('message tabs match replay options while both archives can be inspected and exported separately', async () => {
  const f = fixture(); f.state.rows = [row(1)];
  const detail = { ...row(1), views: { text: '', thought: 'only thought', tools: [] }, native: { responseId: 'sample' } };
  const full = { record: detail, rawRounds: [] };
  f.reply((path) => path.endsWith('/export') ? full : detail);
  await f.context.loadDetail('1');
  assert.deepEqual(f.document.querySelectorAll('[data-view]').map((tab) => tab.dataset.view), ['text', 'thought', 'tools']);
  assert.equal(f.state.view, 'thought');
  f.$('tab-tools').handlers.click();
  assert.equal(f.$('copyView').disabled, true); assert.equal(f.$('replay-tools').disabled, true);
  const files = f.$('readerDetail').children.find((item) => item.className === 'record-files');
  const [, native, archive] = files.children;
  assert.equal(native.textContent, '原始响应'); assert.equal(archive.textContent, '完整 JSON');
  await archive.handlers.click();
  assert.deepEqual(JSON.parse(f.$('archiveContent').textContent), full);
  assert.equal(f.$('archiveReplay').hidden, true);
  f.$('copyArchive').handlers.click(); f.$('saveArchive').handlers.click();
  assert.equal(f.copied[0], f.saved[0][2]); assert.deepEqual(f.saved[0].slice(0, 2), ['1', 'export']);
  assert.deepEqual(f.calls.map((call) => call.path), ['/__ggw/results/1', '/__ggw/results/1/export']);
  f.$('closeArchive').handlers.click();
  await native.handlers.click();
  assert.deepEqual(JSON.parse(f.$('archiveContent').textContent), detail.native);
  assert.equal(f.$('archiveReplay').hidden, false);
  assert.equal(f.state.view, 'tools'); assert.equal(f.$('replay-thought').checked, true);
  await f.$('archiveReplay').handlers.click();
  assert.deepEqual({ ...f.calls.at(-1).options.body }, { resultId: '1' });
});
test('closing a loading archive discards its reply without replacing a newly opened file', async () => {
  const f = fixture(); const detail = { ...row(1), native: { responseId: 'new' }, views: {} };
  let finish; f.reply(() => new Promise((resolve) => { finish = resolve; }));
  const loading = f.context.openArchive(detail, 'export');
  assert.equal(f.$('copyArchive').disabled, true);
  f.$('closeArchive').handlers.click();
  assert.equal(f.calls[0].options.signal.aborted, true);
  await f.context.openArchive(detail, 'native');
  finish({ record: {}, rawRounds: [] }); await loading;
  assert.deepEqual(JSON.parse(f.$('archiveContent').textContent), detail.native);
});
test('the reader cannot arm replay for a detail that is loading or ineligible', async () => {
  const f = fixture(); f.state.rows = [row(1), row(2)];
  let finish;
  f.reply(() => new Promise((resolve) => { finish = resolve; }));
  const loading = f.context.loadDetail('1');
  assert.equal(f.$('replayDetail').disabled, true);
  await f.$('replayDetail').handlers.click();
  finish({ ...row(1), complete: false, native: {}, views: {} });
  await loading;
  assert.equal(f.$('replayDetail').disabled, true);
  await f.$('replayDetail').handlers.click();
  f.reply(() => ({ ...row(2), replayable: false, native: {}, views: {} }));
  await f.context.loadDetail('2');
  assert.equal(f.$('replayDetail').disabled, true);
  await f.$('replayDetail').handlers.click();
  assert.deepEqual(f.calls.map((call) => call.path), ['/__ggw/results/1', '/__ggw/results/2']);
});
test('pagination requests only the selected page and applies server metadata', async () => {
  const f = fixture(); f.reply(() => ({ records: [row(12)], page: 2, totalPages: 3, total: 21, storageBytes: 40_000_000, maxStorageBytes: 50_000_000, cleared: 2 }));
  await f.context.refreshResults(2); assert.equal(f.calls[0].path, '/__ggw/results?page=2');
  assert.equal(f.state.page, 2); assert.equal(f.state.rows.length, 1); assert.match(f.$('resultsSummary').textContent, /40.0 \/ 50 MB/);
  assert.equal(f.$('previousResults').disabled, false); assert.equal(f.$('nextResults').disabled, false);
});
test('new archive versions refresh the visible page without replacing an open reader', async () => {
  const f = fixture();
  let page = { records: [row(1)], page: 1, totalPages: 1, total: 1, version: 'test:1' };
  f.reply((path) => path.includes('?page=') ? page : { ...row(1), native: {}, views: { text: 'synthetic response' } });
  await f.context.refreshResults(1);
  await f.context.loadDetail('1');
  const held = f.$('recordList').children[0];
  const detail = held.children[1];
  await f.context.refreshRecordsForVersion('test:1');
  assert.equal(f.calls.length, 2);
  page = { records: [row(2), row(1), row(3)], page: 1, totalPages: 1, total: 3, version: 'test:2' };
  await f.context.refreshRecordsForVersion('test:2');
  assert.equal(f.calls[2].path, '/__ggw/results?page=1');
  assert.deepEqual(f.$('recordList').children.map((child) => child.dataset.recordId), ['2', '1', '3']);
  assert.equal(f.$('recordList').children[1], held);
  assert.equal(held.children[1], detail);
  assert.equal(f.state.selectedId, '1');
  assert.equal(f.state.recordsVersion, 'test:2');
});

test('turning a page cancels a passive read and a late reply cannot restore the prior page', async () => {
  const f = fixture();
  let previous;
  f.reply((path) => path.endsWith('page=1') ? new Promise((resolve) => { previous = resolve; })
    : { records: [row(12)], page: 2, totalPages: 2, total: 11, version: 'test:3' });
  const pending = f.context.refreshRecordsForVersion('test:2');
  assert.equal(f.state.listBusy, false);
  await f.context.refreshResults(2);
  assert.equal(f.calls[0].options.signal.aborted, true);
  previous({ records: [row(1)], page: 1, totalPages: 2, total: 11, version: 'test:2' });
  await pending;
  assert.equal(f.state.page, 2);
  assert.deepEqual(Array.from(f.state.rows, (record) => record.id), ['12']);
  assert.equal(f.state.recordsVersion, 'test:3');
});

test('clear calls the local clear endpoint and refreshes page one without generating', async () => {
  const f = fixture(); f.reply((path) => path.endsWith('/clear') ? { cleared: 3 } : { records: [], page: 1, totalPages: 1, total: 0, storageBytes: 2000 });
  await f.context.clearResults(); assert.deepEqual(f.calls.map((call) => call.path), ['/__ggw/results/clear', '/__ggw/results?page=1']);
  assert.equal(f.calls[0].options.method, 'POST'); assert.equal(f.state.selectedId, null);
});
test('a successful clear removes open content even when the list refresh fails', async () => {
  const f = fixture(); f.state.rows = [row(1)]; f.state.totalRecords = 11; f.state.totalPages = 2;
  f.state.selectedId = '1'; f.state.detail = { views: { text: 'synthetic text' } }; f.context.renderRows();
  let completeClear;
  f.reply((path) => {
    if (path.endsWith('/clear')) return new Promise((resolve) => { completeClear = resolve; });
    throw new Error('synthetic list failure');
  });
  const clearing = f.context.clearResults();
  assert.equal(f.$('nextResults').disabled, true);
  await f.context.refreshResults(2);
  assert.equal(f.calls.length, 1);
  completeClear({ cleared: 11 }); await clearing;
  assert.equal(f.state.detail, null);
  assert.equal(f.$('recordList').children.length, 0);
  assert.equal(f.$('recordList').hidden, true);
});
test('a redrawn row remains usable after the pending request and replay can be cancelled locally', async () => {
  const f = fixture(); f.state.rows = [row('synthetic-id')]; f.context.renderRows();
  let completeArm;
  f.reply((path) => path.endsWith('/arm') ? new Promise((resolve) => { completeArm = resolve; }) : { state: 'idle' });
  const button = f.$('recordList').children[0].children[0].children[1];
  const arming = f.context.armReplay('synthetic-id', 'pg-synthetic-model', button);
  f.context.renderRows();
  const redrawnButton = f.$('recordList').children[0].children[0].children[1];
  await f.context.armReplay('synthetic-id', 'pg-synthetic-model', redrawnButton);
  completeArm({ state: 'armed', model: 'pg-synthetic-model' }); await arming;
  assert.equal(f.calls.length, 1); assert.equal(f.calls[0].path, '/__ggw/replay/arm');
  assert.deepEqual({ ...f.calls[0].options.body }, { resultId: 'synthetic-id' }); assert.equal(redrawnButton.disabled, false);
  assert.equal(f.$('armedReplay').hidden, false);
  await f.context.cancelReplay();
  assert.equal(f.calls[1].path, '/__ggw/replay/cancel'); assert.equal(f.$('armedReplay').hidden, true);
});

test('sidebar folds restore independently on reload and work without browser storage', () => {
  const sidebar = html.match(/<aside\b[^>]*class="sidebar"[^>]*>([\s\S]*?)<\/aside>/)[1];
  assert.match(sidebar, /id="diagnosticsPanel"/);
  assert.doesNotMatch(html, /limitationsPanel/);
  const remember = script.slice(script.indexOf('    function rememberPanels('), script.indexOf('    rememberPanels(document.'));
  const values = new Map();
  const localStorage = { getItem: (key) => values.get(key), setItem: (key, value) => values.set(key, value) };
  function openPage(window) {
    const panels = [...sidebar.matchAll(/<details\b([^>]*)>/g)].map(([, attrs]) => ({
      id: attrs.match(/\bid="([^"]+)"/)[1], open: /\bopen\b/.test(attrs),
      addEventListener(event, listener) { this[event] = listener; },
    }));
    vm.runInNewContext(remember + '\nrememberPanels(panels);', { window, panels });
    return Object.fromEntries(panels.map((panel) => [panel.id, panel]));
  }
  const first = openPage({ localStorage });
  assert.equal(first.accountListPanel.open, true); assert.equal(first.diagnosticsPanel.open, false);
  first.accountListPanel.open = false; first.accountListPanel.toggle();
  first.diagnosticsPanel.open = true; first.diagnosticsPanel.toggle();
  const restored = openPage({ localStorage });
  assert.equal(restored.accountListPanel.open, false); assert.equal(restored.diagnosticsPanel.open, true);
  assert.equal(restored.modelsPanel.open, false);
  const blocked = openPage({ get localStorage() { throw new Error('storage unavailable'); } });
  assert.equal(blocked.accountListPanel.open, true); assert.doesNotThrow(() => blocked.accountListPanel.toggle());
});
