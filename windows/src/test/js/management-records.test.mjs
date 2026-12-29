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
const source = script.match(/    function verificationLink\(\) \{[\s\S]*?\n    \}/)[0] + '\n' + script.slice(start, end);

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
    count: (n) => String(n), dateLabel: (value) => value, statusLabel: (row) => row.complete ? '完成' : '失败',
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
test('only average rates are shown when available', () => {
  const f = fixture();
  const observed = f.context.rateIndicator({ tokensPerSecond: 16.25, rateKind: 'observed', durationMs: 5158 });
  assert.equal(observed.children[0].textContent, '平均 16.3 Token/s');
  assert.equal(observed.children[2].textContent, '耗时 5.2 秒');
  assert.equal(observed.children[1].attributes['aria-hidden'], 'true');
  assert.match(observed.children[0].title, /首次上游成功响应/);
  const average = f.context.rateIndicator({ tokensPerSecond: 8, rateKind: 'average' });
  assert.equal(average.children[0].textContent, '平均 8.0 Token/s');
  assert.equal(average.children[2].textContent, '耗时 —');
  assert.equal(f.context.rateIndicator({ durationMs: 0 }).children[2].textContent, '耗时 0.0 秒');
  assert.equal(f.context.rateIndicator({ durationMs: 720_032, rateKind: 'average', tokensPerSecond: 10.3 }).children[2].textContent, '耗时 720.0 秒');
  assert.match(average.children[0].title, /含等待/);
  for (const invalid of [undefined, null, -5, NaN, Infinity, '12']) {
    const unknown = f.context.rateIndicator({ tokensPerSecond: invalid, durationMs: invalid });
    assert.equal(unknown.children[2].textContent, '耗时 —');
    assert.equal(unknown.children[0].textContent, '— Token/s');
    assert.doesNotMatch(unknown.children[0].className, /measured/);
  }
});
test('collapsed row shows duration below rate and keeps total tokens in the expanded detail', async () => {
  const f = fixture();
  const saved = { ...row(1), createdAt: '12/12 09:00', durationMs: 12_340, tokensPerSecond: 42.56, rateKind: 'observed', thoughtTokens: 77, totalTokens: 520 };
  f.state.rows = [saved]; f.context.renderRows();
  const line = f.$('recordList').children[0].children[0];
  assert.equal(text(line), 'synthetic-model 平均 42.6 Token/s 耗时 12.3 秒 完成 HTTP 200 回放');
  const rateBlock = line.children[0].children[1];
  assert.equal(rateBlock.children[1].className, 'record-rate-divider');
  assert.equal(rateBlock.children[2].className, 'record-time');
  assert.equal(line.children[1].attributes['aria-label'], '完整回放 synthetic-model');
  f.reply((path) => path.endsWith('/arm') ? { state: 'armed', model: saved.model } :
    { ...saved, native: {}, views: { text: 'synthetic response', thought: 'synthetic fixture' } });
  await line.children[0].handlers.click();
  assert.match(text(f.$('readerDetail')), /12\/12 09:00 耗时 12.3 秒 总 Token 520 正文 3 字 原生思考 77 Token（未收到文本）/);
  f.$('replay-text').checked = false;
  await f.$('record-replay-1').handlers.click();
  assert.deepEqual({ ...f.calls.at(-1).options.body }, { resultId: '1' });
  await f.$('replayDetail').handlers.click();
  assert.equal(JSON.stringify(f.calls.at(-1).options.body), '{"resultId":"1","kinds":["thought"]}');
  assert.equal(f.context.thinkingLabel({ thoughtChars: 4, thoughtTokens: 7 }, true), '原生思考 4 字 / 7 Token');
  assert.equal(f.context.thinkingLabel({ thoughtChars: 0 }, true), '');
  assert.equal(f.context.thinkingLabel({ phase: 'generating' }, false), '暂未收到原生思考');
  assert.equal(f.context.thinkingLabel({ phase: 'waiting' }, false), '');
  f.state.rows = [{ ...row(2), complete: false, replayable: false }]; f.context.renderRows();
  assert.equal(text(f.$('recordList')), 'synthetic-model — Token/s 耗时 — 失败 未记录 回放');
  assert.equal(f.$('record-replay-2').disabled, true);
  await f.$('record-replay-2').handlers.click();
  assert.equal(f.calls.length, 3);
});
test('interrupted generation asks before replaying saved text and thought but never tools', async () => {
  const f = fixture();
  const saved = { ...row(9), complete:false, replayable:false, partialReplayable:true, httpStatus:503, status:'ERROR' };
  f.state.rows = [saved]; f.context.renderRows();
  const button = f.$('record-replay-9');
  assert.equal(button.textContent,'部分回放'); assert.equal(button.disabled,false);
  f.context.window.confirm = () => false;
  await button.handlers.click(); assert.equal(f.calls.length,0);
  f.context.window.confirm = prompt => {
    assert.match(prompt,/未完整结束/); assert.match(prompt,/不执行工具/); return true;
  };
  f.reply((path) => path.endsWith('/arm') ? {state:'armed',model:saved.model,partialText:true,kinds:['text','thought']} :
    {...saved,native:{},views:{text:'fragment',thought:'private',tools:[{}]}});
  await button.handlers.click();
  assert.deepEqual(JSON.parse(JSON.stringify(f.calls.at(-1).options.body)),{resultId:'9',partialText:true});
  assert.match(text(f.$('armedSelection')), /部分回放/);
  await f.context.loadDetail('9');
  assert.equal(f.$('replay-text').checked,true);
  assert.equal(f.$('replay-thought').disabled,false);
  assert.equal(f.$('replay-thought').checked,true);
  assert.equal(f.$('replay-tools').disabled,true);
  assert.match(text(f.$('replayHint')), /正文和原生思考/);
});
test('cumulative average includes first batch and keeps waiting time across rounds', () => {
  const f = fixture();
  const req = {id:'meter',model:'test',phase:'generating',startedAt:20000,averageStart:40000,lastGrowth:50000,generatedTokens:800};
  f.context.renderProgress([req]);
  const display = () => text(f.$('progressRows'));
  assert.match(display(), /80\.0/);
  f.advance(5000); assert.match(display(), /53\.3/);
  f.advance(5000); assert.match(display(), /等待更新/); assert.match(display(), /10 秒无 Token 增长/);
  assert.equal(f.context.liveMetrics(req).rate, 40);
  f.context.renderProgress([{...req,phase:'continuing',round:2,roundStart:50000}]);
  assert.match(display(), /等待第 2 轮 · 10 秒/);
  f.advance(2000); assert.match(display(), /等待第 2 轮 · 12 秒/);
  req.lastGrowth=62000; req.generatedTokens=990; f.context.renderProgress([req]);
  assert.match(display(), /生成中/); assert.doesNotMatch(display(), /等待更新|等待第/);
  assert.equal(f.context.liveMetrics(req).rate, 45);
});
test('live rows show first-output progress and elapsed time while excluding already saved records', () => {
  const f = fixture(); f.state.rows = [row(1)];
  f.context.renderProgress([
    { id: '1', model: 'saved-model', phase: 'saving' },
    { id: '2', model: 'waiting-model', phase: 'waiting', startedAt: 45_000 },
    { id: '3', model: 'generating-model', phase: 'generating', startedAt: 40_000, firstOutputMs: 800, thoughtTokens: 20 },
    { id: '4', model: 'saving-model', phase: 'saving', startedAt: 30_000, durationMs: 11_000 },
    { id: '5', model: 'thinking-model', phase: 'thinking', startedAt: 45_000, thoughtTokens: 315, thinkingControl:'HIGH' },
  ]);
  assert.equal(f.$('progressPanel').hidden, false);
  assert.equal(f.$('progressRows').children.length, 4);
  assert.doesNotMatch(text(f.$('progressRows')), /saved-model/);
  const [waiting, generating, saving, thinking] = f.$('progressRows').children;
  assert.match(text(thinking), /思考中/); assert.match(text(thinking), /思考 315 Token/);
  assert.match(text(thinking), /thinking-model-High/);
  assert.equal(f.context.modelLabel('carbon-high',{thinkingControl:'HIGH'}),'carbon-High');
  assert.equal(f.context.modelLabel('hydrogen',{thinkingControl:'DEFAULT'}),'hydrogen-Default');
  assert.equal(f.context.effortLabel({thinkingControl:'XHIGH'}),'Xhigh');
  assert.equal(f.context.effortLabel({thinkingControl:'BUDGET:4096'}),'Budget4096');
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
test('stop follows one live request across updates and never targets a replacement or saved result', async () => {
  const f = fixture();
  const target = {id:'a', model:'carbon', phase:'waiting', stopKey:'only-a'};
  const second = {id:'b', model:'carbon', phase:'generating', stopKey:'only-b'};
  const saving = {id:'c', model:'carbon', phase:'saving'};
  const buttons = () => f.$('progressRows').children.flatMap(el => el.children[1].children.filter(c => c.tag === 'button'));
  f.context.renderProgress([target,second,saving]);
  assert.equal(buttons().length, 2);
  const first = buttons()[0];
  f.context.renderProgress([{...target,phase:'thinking'},second,saving]);
  assert.equal(buttons()[0],first);
  f.reply(() => ({stopping:true}));
  await Promise.all([first.handlers.click(), first.handlers.click()]);
  assert.equal(f.calls.length,1);
  assert.equal(f.calls[0].path,'/__ggw/progress/stop');
  assert.equal(f.calls[0].options.method,'POST');
  assert.equal(f.calls[0].options.body.key,'only-a');
  f.context.renderProgress([second,{...target,stopKey:null,phase:'stopping',lastGrowth:1},saving]);
  assert.match(text(f.$('progressRows')), /停止中/);
  assert.equal(buttons().length,1);
  assert.notEqual(buttons()[0],first);
  assert.equal(buttons()[0].disabled,false);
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
test('successful records omit old failed attempts and keep independent archive warnings', async () => {
  const f = fixture(); f.state.rows = [row(1), row(2)];
  const attempts = [{round:1,httpStatus:429,googleError:{message:'previous failure'}}, {round:2,httpStatus:200,localNote:'delivered'}];
  f.reply(() => ({ ...row(1), native:{}, views:{text:'hello'}, upstreamResponses:attempts }));
  await f.context.loadDetail('1');
  assert.equal(f.$('resultWarning').hidden,true);
  assert.doesNotMatch(text(f.$('readerDetail')), /previous failure|delivered/);
  f.reply(() => ({ ...row(2), native:{}, views:{}, warning:'separate warning', upstreamResponses:attempts }));
  await f.context.loadDetail('2');
  assert.equal(f.$('resultWarning').textContent,'separate warning');
});
test('503 appears once with the Google original and Chinese in a single box', async () => {
  const f = fixture(); f.state.rows = [row(1)];
  const message = 'This model is currently experiencing high demand. Spikes in demand are usually temporary. Please try again later.';
  const googleError = {httpStatus:503, status:'UNAVAILABLE', message};
  f.reply(() => ({ ...row(1), complete:false, httpStatus:503, googleError, warning:message,
    upstreamResponses:[{round:1,httpStatus:503,localNote:'HIGH_DEMAND',googleError}], native:{}, views:{} }));
  await f.context.loadDetail('1');
  const box = f.$('resultWarning');
  assert.equal(box.hidden,false); assert.equal(box.dataset.kind,'error');
  assert.deepEqual(box.children.map(n=>n.textContent),['Google · HTTP 503 · UNAVAILABLE',message,'当前模型请求量很大。高峰通常只持续一段时间，请稍后重试。']);
  const shown = text(f.$('readerDetail'));
  assert.equal(shown.split(message).length,2);
  assert.doesNotMatch(shown,/HIGH_DEMAND|上游第|网关 HTTP|记录未完成/);
  assert.equal(f.state.detail.upstreamResponses[0].localNote,'HIGH_DEMAND');
});
test('last upstream failure wins, never mislabel a successful transport or private warning as the original', async () => {
  const f = fixture(); f.state.rows = [row(1)];
  const original = {httpStatus:200,status:'UNAUTHENTICATED',localStatus:401,message:'Request is missing required authentication credential.'};
  f.reply(() => ({ ...row(1), complete:false, httpStatus:401, warning:'local duplicate',
    upstreamResponses:[{httpStatus:429,googleError:{message:'older'}},{httpStatus:200,googleError:original}], native:{},views:{} }));
  await f.context.loadDetail('1');
  const out = text(f.$('resultWarning'));
  assert.match(out,/UNAUTHENTICATED.*Request is missing.*缺少有效的身份凭据/);
  assert.doesNotMatch(out,/HTTP 200|older|local duplicate|需要重新登录/);
});
test('cache labels reflect upper bound, missing data and reported counts', () => {
  const f=fixture(), label=f.context.cacheLabel;
  assert.equal(label({}), ''); assert.equal(label({inputTokens:0}), '');
  assert.match(label({inputTokens:170235,cacheTokens:168188}),/168188 Token（98.8%）/);
  assert.match(label({inputTokens:12}),/未报告/);
  assert.match(label({inputTokens:12,cacheTokens:0}),/0.0%/);
  assert.match(label({inputTokens:12,cacheTokens:15}),/未报告/);
});
test('historical verification records offer only the official link, even with an unexpected URL in the error', async () => {
  const f = fixture(); f.state.rows = [row(1)];
  f.reply(() => ({ ...row(1), complete: false, httpStatus: 403, googleError: {
    httpStatus: 403, message: 'Your account must be verified before it can continue using the Gemini API. https://unexpected.invalid'
  }, native: {}, views: { text: '' } }));
  await f.context.loadDetail('1');
  const warning = f.$('resultWarning');
  assert.match(text(warning), /先完成验证.*Gemini API/);
  assert.equal(warning.children.at(-1).href, 'https://aistudio.google.com/verify-account');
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
  assert.deepEqual(f.document.querySelectorAll('[data-view]').filter(tab => !tab.hidden).map((tab) => tab.dataset.view), ['text', 'thought', 'tools']);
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
test('system UI font is shared across the management page', () => {
  const styles = html.match(/<style>([\s\S]*?)<\/style>/)[1];
  assert.match(styles, /--sans:\s*system-ui, sans-serif/);
  assert.doesNotMatch(styles, /Inter,|Arial|DengXian|Segoe UI|Microsoft YaHei|Cascadia Mono|Consolas/);
});

test('record checkboxes apply immediately, keep filters across pages and refresh, then restore all', async () => {
  const f = fixture();
  const modelCounts = { helium: 12, neon: 6, carbon: 11 };
  const page = (total, page = 1) => ({ records: [row(page)], modelCounts, page, totalPages: Math.ceil(total / 10), total, totalAll: 29 });
  const check = (name, checked = true) => {
    const input = f.$('recordFilterMenu').children.find(el => el.children[0].value === name).children[0];
    input.checked = checked;
    return input.handlers.change();
  };
  const checked = () => f.$('recordFilterMenu').children.map(item => item.children[0]).filter(i => i.checked).map(i => i.value);
  f.reply(() => page(29, 2)); await f.context.refreshResults(2);
  assert.equal(f.$('recordFilterButton').disabled, false);
  assert.deepEqual(checked(), ['']);
  f.reply(() => page(12)); await check('helium');
  assert.equal(f.calls.at(-1).path, '/__ggw/results?page=1&model=helium');
  assert.equal(f.$('recordCount').textContent, '12 / 29');
  assert.equal(f.$('recordFilterText').textContent, 'helium');
  assert.deepEqual(checked(), ['helium']);
  f.reply(() => page(12, 2)); await f.context.refreshResults(2);
  await f.context.refreshRecordsForVersion('updated');
  assert.equal(f.calls.at(-1).path, '/__ggw/results?page=2&model=helium');
  f.reply(() => page(18)); await check('neon');
  assert.equal(f.calls.at(-1).path, '/__ggw/results?page=1&model=helium&model=neon');
  assert.equal(f.$('recordCount').textContent, '18 / 29');
  assert.deepEqual(checked(), ['helium', 'neon']);
  f.reply(() => page(6)); await check('helium', false);
  assert.deepEqual(checked(), ['neon']);
  f.reply(() => page(29)); await check('');
  assert.equal(f.calls.at(-1).path, '/__ggw/results?page=1');
  assert.equal(f.$('recordCount').textContent, '29');
  assert.equal(f.$('recordFilterText').textContent, '全部模型');
  assert.deepEqual(checked(), ['']);
});

test('rapid changes ignore stale requests and a failed filter keeps the last working selection', async () => {
  const f = fixture();
  const page = { records: [row(1)], modelCounts: { a: 1, b: 1, c: 1 }, page: 1, totalPages: 1, total: 3, totalAll: 3 };
  f.reply(() => page); await f.context.refreshResults();
  let finish;
  f.reply(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.context.selectRecordModel('a', true);
  f.reply(() => ({ ...page, total: 2 }));
  await f.context.selectRecordModel('b', true);
  assert.equal(f.calls[1].options.signal.aborted, true);
  finish({ ...page, total: 1 }); await pending;
  assert.equal(f.$('recordCount').textContent, '2 / 3');
  f.reply(() => { throw new Error('synthetic failure'); });
  await f.context.selectRecordModel('', true);
  assert.equal(f.$('recordFilterText').textContent, '已选 2 个模型');
  assert.equal(f.state.listBusy, false);
  f.reply(() => ({ ...page, records: [], total: 0 }));
  await f.context.refreshResults();
  assert.equal(f.calls.at(-1).path, '/__ggw/results?page=1&model=a&model=b');
  assert.equal(f.$('resultsEmptyTitle').textContent, '暂无匹配记录');
});

test('pagination requests only the selected page and applies server metadata', async () => {
  const f = fixture(); f.reply(() => ({ records: [row(12)], page: 2, totalPages: 3, total: 21, storageBytes: 40_000_000, cleared: 2 }));
  await f.context.refreshResults(2); assert.equal(f.calls[0].path, '/__ggw/results?page=2');
  assert.equal(f.state.page, 2); assert.equal(f.state.rows.length, 1); assert.match(f.$('resultsSummary').textContent, /40.0 \/ 200 MB/);
  assert.equal(f.$('archiveBudget').max, 200_000_000);
  assert.equal(f.$('storageLimit').textContent, '200 MB');
  assert.equal(f.$('previousResults').disabled, false); assert.equal(f.$('nextResults').disabled, false);
});

test('record storage meter and text follow the shared budget reported by the service', async () => {
  const f = fixture();
  f.reply(() => ({ records: [row(1)], page: 1, totalPages: 1, total: 1, storageBytes: 30_000_000, maxStorageBytes: 120_000_000 }));
  await f.context.refreshResults();
  assert.equal(f.$('archiveBudget').max, 120_000_000);
  assert.equal(f.$('archiveBudget').value, 30_000_000);
  assert.equal(f.$('storageLimit').textContent, '120 MB');
  assert.match(f.$('resultsSummary').textContent, /30\.0 \/ 120 MB/);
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
test('uppercase archived statuses separate real disconnects and truncation from service errors without inferring elapsed time', async () => {
  const f = fixture();
  const cases = [
    ['ERROR', 503, 'error'], ['ARCHIVE_FAILED', 200, 'error'], ['ARCHIVE_INVALID', null, 'error'],
    ['SUCCESS', 200, 'error'], ['CANCELLED', 499, 'warning'], ['truncated', 200, 'warning'],
    ['INTERRUPTED', 499, 'warning'], ['failed', 429, 'error'],
  ];
  for (const [status, httpStatus, tone] of cases) {
    const record = { ...row(1), complete: false, status, httpStatus, durationMs: 200, replayable: false };
    assert.equal(f.context.recordTone(record), tone);
  }
  assert.equal(f.context.recordTone({ ...row(1), durationMs: 8000, status: 'SUCCESS', httpStatus: 200 }), 'ok');
});
test('replay follows the exact delivery ID through redraw and receiving, shows success once, then restores the button', async () => {
  const f = fixture(), saved = row(1), messages = [];
  f.context.showMessage = (...args) => messages.push(args);
  f.state.rows = [saved]; f.context.renderRows();
  const base = { session: 'mock-session', state: 'idle', sending: [], receipts: {} };
  const data = { resultId: saved.id, model: saved.model, deliveryId: 'item-A' };
  const waiting = { ...base, revision: 1, state: 'armed', ...data };
  f.reply(() => waiting);
  const button = () => f.$('record-replay-1');
  await button().handlers.click();
  assert.equal(button().textContent, '等待回放');
  assert.equal(button().disabled, true);
  assert.equal(f.$('armedModel').textContent, 'synthetic-model');
  f.context.renderRows();
  assert.equal(button().textContent, '等待回放');
  f.context.renderReplayStatus({ ...base, revision: 2, sending: [data] });
  assert.equal(button().textContent, '回放中');
  assert.match(text(f.$('replayActivity')), /synthetic-model 回放中/);
  f.context.renderReplayStatus(waiting);
  f.context.renderReplayStatus({ state: 'idle', oneShot: true });
  assert.equal(button().textContent, '回放中');
  f.advance(600);
  const done = { ...base, revision: 3, receipts: { 'item-A': 'completed' } };
  f.context.renderReplayStatus(done);
  f.context.renderReplayStatus(done);
  assert.equal(button().textContent, '回放完成');
  assert.equal(button().dataset.phase, 'completed');
  assert.equal(messages.length, 1);
  assert.deepEqual(messages[0].slice(0, 2), ['回放完成', 'success']);
  [...f.timers.values()].find((t) => t.delay === 3200).callback();
  assert.equal(button().textContent, '回放');
  assert.equal(button().disabled, false);
  assert.equal(f.$('replayActivity').hidden, true);
  f.context.renderReplayStatus({ ...done, revision: 4 });
  assert.equal(messages.length, 1);
  assert.equal(f.calls.length, 1);
});
test('rapid delivery can finish before arm returns; only the matching confirmed receipt celebrates', async () => {
  const f = fixture(), saved = row(1), messages = [];
  f.context.showMessage = (...args) => messages.push(args);
  f.state.rows = [saved]; f.context.renderRows();
  const base = { session: 'one', state: 'idle', sending: [], receipts: {} };
  const waiting = { ...base, state: 'armed', deliveryId: 'quick', resultId: saved.id, model: saved.model, revision: 2 };
  const done = { ...base, revision: 4, receipts: { quick: 'completed' } };
  let release;
  f.reply(() => new Promise(resolve => { release = resolve; }));
  const button = f.$('record-replay-1');
  const pending = button.handlers.click();
  f.context.renderReplayStatus(done);
  release(waiting); await pending;
  assert.equal(button.textContent, '回放中');
  const short = [...f.timers.values()].find((t) => t.delay === 360);
  assert.ok(short); short.callback();
  assert.equal(button.textContent, '回放完成');
  assert.equal(messages[0][0], '回放完成');
  f.context.renderReplayStatus({ ...waiting, revision: 5, deliveryId: 'another' });
  assert.equal(button.textContent, '等待回放');
  assert.equal([...f.timers.values()].filter(t => t.delay === 3200).length, 0);
  f.context.renderReplayStatus({ ...done, revision: 6 });
  assert.equal(button.textContent, '回放');
  assert.equal(messages.length, 1);
});
test('idle alone, replacement, cancellation, a stale session and failed sends never report a completed replay', () => {
  for (const outcome of [undefined, 'failed', 'cancelled']) {
    const f = fixture(), saved = row(1), messages = [];
    f.context.showMessage = (...args) => messages.push(args);
    f.state.rows = [saved]; f.context.renderRows();
    const wait = { session: 'test', revision: 1, state: 'armed', deliveryId: 'one', resultId: saved.id, model: saved.model };
    const finish = { session: 'test', revision: 2, state: 'idle', receipts: { old: 'completed', one: outcome } };
    f.context.renderReplayStatus({ ...finish, revision: 0 });
    f.context.renderReplayStatus(wait);
    f.context.renderReplayStatus(finish);
    const phase = f.$('record-replay-1').dataset.phase;
    assert.equal(phase, outcome || '');
    f.context.renderReplayStatus({ session: 'new', revision: 0, state: 'idle' });
    f.context.renderReplayStatus({ ...wait, revision: 3 });
    assert.equal(f.$('record-replay-1').textContent, '回放');
    assert.equal(messages.some(([text]) => text === '回放完成'), false);
  }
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

test('clear invalidates a late diagnostics list and export even if page-one reload fails', async () => {
  const f = fixture();
  f.reply(() => ({ records: [{ id: 'fake', operation: 'ListModels' }], page: 2, totalPages: 3, total: 21, version: 'old' }));
  await f.context.refreshDiagnostics(2);
  const save = f.$('diagnosticsList').children[0].children[0].children[1].children[1];
  let finishList, finishSave;
  f.reply((path) => {
    if (path.endsWith('/clear')) return { cleared: 21 };
    if (path.includes('diagnostics?')) return new Promise((resolve) => { finishList = resolve; });
    if (path.endsWith('/fake')) return new Promise((resolve) => { finishSave = resolve; });
    throw new Error('page one not available');
  });
  const reading = f.context.refreshDiagnostics(3);
  const saving = save.handlers.click();
  await f.context.clearResults();
  assert.equal(f.calls[1].options.signal.aborted, true);
  assert.equal(f.calls[2].options.signal.aborted, true);
  finishList({ records: [{ id: 'obsolete' }], page: 3, totalPages: 3, total: 21, version: 'stale' });
  finishSave({ rawResponse: 'obsolete' });
  await Promise.all([reading, saving]);
  assert.equal(f.saved.length, 0);
  assert.equal(f.state.diagnosticsPage, 1); assert.equal(f.state.diagnosticsTotalPages, 1);
  assert.equal(f.state.diagnosticsVersion, null);
  assert.equal(f.$('diagnosticsSummary').textContent, '· 0 条');
  assert.equal(f.$('diagnosticsPages').hidden, true);
  assert.match(text(f.$('diagnosticsList')), /还没有上游诊断/);
  assert.equal(f.$('diagnosticsRefresh').disabled, false);
  assert.equal(f.timers.size, 0);
});
test('a stalled diagnostic read times out, unlocks controls and accepts a new page', async () => {
  const f = fixture();
  let finishOld; const errors = [];
  f.context.errorAt = (id, message) => { if (message) errors.push([id, message]); };
  f.reply(() => new Promise((resolve) => { finishOld = resolve; }));
  const pending = f.context.refreshDiagnostics(1);
  assert.equal(f.$('diagnosticsRefresh').disabled, true);
  const timer = [...f.timers.values()].find((item) => item.delay === 10000);
  assert.ok(timer); timer.callback(); await pending;
  assert.equal(f.calls[0].options.signal.aborted, true);
  assert.deepEqual(errors, [['diagnosticsError', '诊断读取超时，请重试。']]);
  assert.equal(f.$('diagnosticsRefresh').disabled, false);
  f.reply(() => ({ records: [], page: 1, totalPages: 1, total: 0, version: 'new' }));
  await f.context.refreshDiagnostics(1);
  finishOld({ records: [], page: 2, totalPages: 2, total: 20, version: 'stale' });
  await Promise.resolve();
  assert.equal(f.state.diagnosticsVersion, 'new'); assert.equal(f.timers.size, 0);
});
test('hiding and reopening cannot let an older diagnostic read unlock or replace the new one', async () => {
  const f = fixture(); f.$('diagnosticsPanel').open = true;
  const start = script.indexOf('    function pausePageRefresh()');
  vm.runInContext(script.slice(start, script.indexOf('    function resumePageRefresh()', start)), f.context);
  const pending = [];
  f.reply(() => new Promise((resolve) => pending.push(resolve)));
  const first = f.context.refreshDiagnosticsForVersion('v1');
  f.document.hidden = true; f.context.pausePageRefresh();
  assert.equal(f.calls[0].options.signal.aborted, true);
  await f.context.refreshDiagnostics();
  assert.equal(f.calls.length, 1);
  f.document.hidden = false;
  const next = f.context.refreshDiagnosticsForVersion('v2');
  pending[0]({ records: [], page: 2, totalPages: 2, version: 'v1' }); await first;
  assert.equal(f.$('diagnosticsRefresh').disabled, true);
  pending[1]({ records: [], page: 1, totalPages: 1, version: 'v2' }); await next;
  assert.equal(f.state.diagnosticsVersion, 'v2');
  assert.equal(f.$('diagnosticsRefresh').disabled, false); assert.equal(f.timers.size, 0);
});

test('one reason per final outcome, including resets, local stops and previous errors', () => {
  const f = fixture();
  f.state.rows = [row(1), { ...row(2), complete: false, httpStatus: 502 }, { ...row(3), complete: false, httpStatus: 503 }];
  f.context.renderRows();
  assert.match(text(f.$('recordList')), /完成 HTTP 200.*失败 HTTP 502.*失败 HTTP 503/);
  const info = f.context.failureInfo;
  const cancel = info({httpStatus:502, warning:'Google 上游主动取消了本次请求（stream was reset: CANCEL）'});
  assert.equal(cancel.original,'stream was reset: CANCEL'); assert.match(cancel.reason,/无法确定/);
  assert.match(info({httpStatus:502, warning:'Go signer rejected proof.mint'}).reason, /本地签名组件拒绝/);
  const limit=info({httpStatus:502,googleError:{httpStatus:429}});
  assert.match(limit.title,/HTTP 429/); assert.doesNotMatch(limit.title,/502/);
  assert.match(info({httpStatus:403,googleError:{httpStatus:403,source:'previous'}}).title,/上次错误/);
  const manual=info({httpStatus:499,warning:'用户已停止上游生成。',upstreamResponses:[{httpStatus:503,googleError:{message:'prior error'}}]});
  assert.equal(manual.original,'用户已停止上游生成。'); assert.equal(manual.reason,'');
  assert.doesNotMatch(manual.title,/Google|503/);
});

test('Decisions limits are identified as per-project references, outside usable balances', () => {
  const section = html.split('class="decision-ref"')[1].split('</section>')[0];
  assert.match(section, /2333\/v1beta\/decisions/); assert.match(section, /实际剩余额度未知/);
  assert.match(section, /Gemini API Key/); assert.match(section, /确认项目是否启用计费/);
  for (const model of ['gemini-decision-1','gemini-decision-2']) assert.ok(section.includes(model));
  assert.equal(section.split('10,000').length,3); assert.equal(section.split('50,000').length,3);
});

test('native thought reader distinguishes counters, absent output and incomplete requests without using story text', async () => {
  const f = fixture(); f.state.rows = [row(1), row(2), row(3), row(4)];
  const records = [ {thoughtTokens: 107}, {thinkingControl:'LOW'}, {complete:false}, {native:{usageMetadata:{thoughtsTokenCount:45}}} ];
  f.reply(path=>{const n=Number(path.split('/').at(-1)); return {...row(n),native:{},views:{text:'<think_nya>正文标签</think_nya>',thought:''},...records[n-1]};});
  for(const [index, pattern] of [/107 个思考 Token/, /Low.*没有返回/, /请求未完整结束/, /45 个思考 Token/].entries()) {
    await f.context.loadDetail(String(index+1)); f.$('tab-thought').handlers.click();
    assert.match(f.$('resultContent').textContent,pattern);
    assert.doesNotMatch(f.$('resultContent').textContent,/正文标签/);
    assert.equal(f.context.viewText(),''); assert.equal(f.$('copyView').disabled,true); assert.equal(f.$('saveView').disabled,true);
    assert.equal(f.$('replay-thought').disabled,true);
    assert.doesNotMatch(f.$('resultContent').textContent,/预设思考|预设简报/);
  }
});
test('story markup is kept intact for display, copying and replay without preset-specific tabs', async () => {
  const f = fixture(); f.state.rows = [row(1),row(2),row(3)];
  const examples = ['  <think_nya~>构思</think_nya~>\n剧情', '<tw_plan>简报</tw_plan>内容',
    '<think_nya>示例 \x60</think_nya>\x60 结束</think_nya><game>正文</game>'];
  f.reply(path => { const id = Number(path.split('/').at(-1)); return {...row(id),native:{},views:{text: examples[id-1], thought:'原生'}}; });
  for (const [index, story] of examples.entries()) {
    await f.context.loadDetail(String(index + 1));
    assert.equal(f.context.viewText(), story);
    assert.equal(f.$('resultContent').textContent, story);
    assert.equal(f.$('tab-thought').textContent,'原生思考 · 2 字');
    assert.equal(f.state.detail.views.text, story);
    assert.deepEqual([...f.context.selectedReplayKinds()], ['text','thought']);
    f.context.outputView('copy');
    assert.equal(f.copied.at(-1), story);
    f.$('tab-thought').handlers.click();
    assert.equal(f.context.viewText(), '原生');
  }
});
test('native thought view copies exactly the returned text even when visible text contains CatGod tags', async () => {
  const f = fixture(); f.state.rows = [row(1)];
  f.reply(()=>({...row(1),native:{},views:{text:'<think_nya>正文标签</think_nya>',thought:'上游返回文本'}}));
  await f.context.loadDetail('1'); f.$('tab-thought').handlers.click(); f.context.outputView('copy');
  assert.equal(f.$('resultContent').textContent,'上游返回文本'); assert.deepEqual(f.copied,['上游返回文本']);
});
