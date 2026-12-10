import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)?.[1];
assert.ok(script);
const start = script.indexOf('    function renderRegionPause(status)');
const end = script.indexOf('    function showMessage(', start);
assert.ok(start >= 0 && end > start);

test('region pause separates saved Google error from local guidance and exposes only a local resume action', () => {
  const elements = new Map();
  const $ = (id) => {
    if (!elements.has(id)) elements.set(id, { hidden: false, disabled: false, textContent: '' });
    return elements.get(id);
  };
  const state = { regionResumeBusy: false };
  const context = vm.createContext({ $, state });
  vm.runInContext(script.slice(start, end), context);
  context.renderRegionPause({ regionPaused: true, regionPause: 'local pause', active: 0 });
  assert.equal($('regionNotice').hidden, false);
  assert.match($('regionGoogleMissing').textContent, /没有保存 Google 原始错误字段/);
  assert.equal($('resumeRegionCalls').disabled, false);

  context.renderRegionPause({ regionPaused: true, regionPause: 'local pause', active: 1,
    regionGoogleError: { httpStatus: 403, status: 'PERMISSION_DENIED', message: 'synthetic Google message' } });
  assert.equal($('regionGoogleOriginal').textContent, 'synthetic Google message');
  assert.match($('regionGoogleLabel').textContent, /HTTP 403 · PERMISSION_DENIED/);
  assert.equal($('resumeRegionCalls').disabled, true);

  context.renderRegionPause({ regionPaused: false });
  assert.equal($('regionNotice').hidden, true);
});

test('a status reply started before recovery cannot redraw the stale pause banner', async () => {
  const start = script.indexOf('    async function refreshStatus()');
  const end = script.indexOf('    async function refreshAccount(id)', start);
  assert.ok(start >= 0 && end > start);
  const elements = new Map();
  const $ = (id) => {
    if (!elements.has(id)) elements.set(id, { textContent: '', hidden: false, disabled: false, replaceChildren() {} });
    return elements.get(id);
  };
  const state = { regionRevision: 0, replayBusy: false, replayRevision: 0, statusBusy: false,
    statusRequest: null, statusTimer: null, refreshing: new Set() };
  const renders = [];
  let resolveStatus;
  const context = vm.createContext({ $, state, accountUi: { revision: 0 }, replayPortUi: { revision: 0 }, renderReplayPort() {}, document: { hidden: false },
    liveProgress: { online: false }, phaseNames: {},
    AbortController, Date, Number, String, JSON, Math,
    setTimeout: () => 1, clearTimeout: () => {}, scheduleStatus() {}, renderReplayStatus() {},
    renderRegionPause: (status) => renders.push(status), renderConnectionAddress() {},
    refreshRecordsForVersion() {}, renderAccounts() {}, count: String, errorAt() {},
    api: () => new Promise((resolve) => { resolveStatus = resolve; }),
  });
  vm.runInContext(script.slice(start, end), context);
  const pending = context.refreshStatus();
  state.regionRevision += 1;
  resolveStatus({ accounts: [], replay: { state: 'idle' }, regionPaused: true,
    regionPause: 'stale local pause', phase: 'RUNNING', active: 0, limitations: [] });
  await pending;
  assert.deepEqual(renders, []);
});
