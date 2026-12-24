import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
function section(name) { const start = html.indexOf('// ' + name + ':start'); const end = html.indexOf('// ' + name + ':end', start); assert.ok(start >= 0 && end > start); return html.slice(start, end); }
function fixture() {
  const elements = new Map(); const requests = []; const listeners = {}; let confirmed = false; let responder = async () => ({});
  function element(tag = 'div', text = '') { return { tag, textContent: text, children: [], handlers: {}, attrs: {}, dataset: {}, value: '', checked: false, hidden: false, disabled: false, open: true,
    append(...items) { this.children.push(...items); }, replaceChildren(...items) { this.children = items; },
    setAttribute(name, value) { this.attrs[name] = value; }, getAttribute(name) { return this.attrs[name] ?? null; },
    addEventListener(name, handler) { this.handlers[name] = handler; },
    showModal() { this.shown = true; }, close() { this.open = false; },
    focus() { document.activeElement = this; },
    querySelector() { if (!this.summary) this.summary = element('summary'); return this.summary; },
    querySelectorAll() { const found = []; const walk = (item) => { if (item.tag === 'input') found.push(item); for (const child of item.children) walk(child); }; this.children.forEach(walk); return found; },
  }; }
  const $ = (id) => { if (!elements.has(id)) elements.set(id, element()); return elements.get(id); };
  const document = { hidden: false, createElementNS(_namespace, tag) { return element(tag); }, addEventListener(type, handler) { listeners[type] = handler; } };
  const context = vm.createContext({ $, document, window: { addEventListener(type, handler) { listeners[type] = handler; } }, AbortController,
    node(tag, className, text) { const item = element(tag, text); item.className = className || ''; return item; },
    state: { refreshing: new Set(), accountFingerprint: null }, refreshAccount() {}, refreshStatus: async () => {},
    api: async (path, options = {}) => { requests.push({ path, options }); return responder(path, options); },
    showMessage() {}, errorAt() {}, confirm: () => confirmed,
  });
  vm.runInContext(section('account-management') + '\n' + section('model-management'), context);
  return { $, requests, context, document, listeners, confirm(value) { confirmed = value; }, respond(fn) { responder = fn; },
    render(accounts) { context.renderAccounts(accounts); }, text() { const text = (item) => [item.textContent, ...item.children.map(text)].join(' '); return text($('accounts')); },
    eye() { return $('accounts').children[0].children[0].children[1]; },
  };
}
const account = { id: 'synthetic-one', label: '虚构账号', tier: 'Free', enabled: true, available: true, expired: false };
test('the eye changes its icon and label on demand while keeping keyboard focus', async () => {
  const f = fixture(); f.respond(async () => ({ email: 'synthetic@example.invalid' })); f.render([account]);
  assert.equal(f.requests.length, 0); assert.doesNotMatch(f.text(), /example/);
  const hiddenIcon = f.eye().children[0].children[0].getAttribute('d');
  assert.equal(f.eye().getAttribute('aria-expanded'), 'false');
  assert.equal(f.eye().getAttribute('aria-label'), '查看账号邮箱');
  f.eye().focus();
  await f.eye().handlers.click(); assert.equal(f.requests.length, 1); assert.equal(f.requests[0].path, '/__ggw/accounts/synthetic-one/email'); assert.match(f.text(), /synthetic@example.invalid/);
  assert.equal(f.eye().getAttribute('aria-expanded'), 'true');
  assert.equal(f.eye().getAttribute('aria-label'), '隐藏账号邮箱');
  assert.notEqual(f.eye().children[0].children[0].getAttribute('d'), hiddenIcon);
  assert.equal(f.document.activeElement, f.eye());
  await f.eye().handlers.click(); assert.equal(f.requests.length, 1); assert.doesNotMatch(f.text(), /example/);
  assert.equal(f.eye().children[0].children[0].getAttribute('d'), hiddenIcon);
});
test('hidden page discards a pending email reply', async () => {
  const f = fixture(); let finish; f.respond(() => new Promise((resolve) => { finish = resolve; })); f.render([account]);
  const pending = f.context.toggleAccountEmail(account.id); f.document.hidden = true; f.listeners.visibilitychange(); finish({ email: 'synthetic@example.invalid' }); await pending;
  assert.doesNotMatch(f.text(), /example/); assert.equal(f.requests[0].options.signal.aborted, true);
});
test('account refresh shows original Google error in red and local guidance in yellow', async () => {
  const f = fixture(); f.render([account]);
  const popupStart = html.indexOf('    function showGoogleError(error, supplement) {');
  const popupEnd = html.indexOf('    function showMessage(message', popupStart);
  const refresh = html.match(/    async function refreshAccount\(id\) \{[\s\S]*?\n    \}/)?.[0];
  assert.ok(popupStart >= 0 && popupEnd > popupStart && refresh);
  vm.runInContext(html.slice(popupStart, popupEnd) + '\n' + refresh, f.context);
  const local = '账号刷新未完成，请检查代理网络。';
  const original = 'User location is not supported for the API use.';
  f.respond(async () => { throw Object.assign(new Error(local), { googleError: {
    httpStatus: 403, status: 'PERMISSION_DENIED', message: original, source: 'current',
  } }); });
  await f.context.refreshAccount(account.id);
  assert.equal(f.requests[0].path, '/__ggw/accounts/synthetic-one/refresh');
  assert.equal(f.$('googleErrorDialog').shown, true);
  assert.match(f.$('googleErrorOriginal').textContent, /HTTP 403 · PERMISSION_DENIED/);
  assert.match(f.$('googleErrorOriginal').textContent, new RegExp(original));
  assert.equal(f.$('googleErrorSupplement').textContent, local);
});
test('deletion requires confirmation and uses its own account route', async () => {
  const f = fixture(); f.render([account]); await f.context.deleteAccount(account.id); assert.equal(f.requests.length, 0);
  f.confirm(true); await f.context.deleteAccount(account.id); assert.equal(f.requests.length, 1); assert.equal(f.requests[0].path, '/__ggw/accounts/synthetic-one/delete'); assert.equal(f.requests[0].options.method, 'POST'); assert.doesNotMatch(f.text(), /虚构账号/);
});
test('account toggle saves the requested state and keeps the existing row', async () => {
  const f = fixture(); f.render([account]); f.respond(async (_path, { body }) => ({ available: body.enabled }));
  const toggle = () => f.$('accounts').children[0].children[1].children[1].children[1];
  assert.equal(toggle().textContent, '停用'); toggle().focus();
  await toggle().handlers.click();
  assert.equal(f.requests[0].path, '/__ggw/accounts/synthetic-one/enabled');
  assert.equal(f.requests[0].options.method, 'POST');
  assert.equal(f.requests[0].options.body.enabled, false);
  assert.match(f.text(), /虚构账号.*已停用/); assert.equal(toggle().textContent, '启用');
  assert.equal(f.document.activeElement, toggle());
  await toggle().handlers.click();
  assert.equal(f.requests[1].options.body.enabled, true);
  assert.equal(toggle().textContent, '停用');
});
test('a rejected account toggle leaves its current state visible', async () => {
  const f = fixture(); f.render([account]); f.respond(async () => { throw Error('synthetic active request'); });
  await f.context.setAccountEnabled(account.id, false);
  assert.equal(f.requests.length, 1);
  assert.doesNotMatch(f.text(), /已停用/); assert.match(f.text(), /可用/);
});
test('manual directory sync fetches live rows, keeps edits and removes retired options', async () => {
  const f = fixture();
  const row = id => ({ id, baseId: id, fakeStream: false, selected: true, available: true });
  f.context.renderModelChoices({ models: [row('gemini-4-argon'), row('gemini-4-neon')] });
  f.$('liveModelsNone').handlers.click();
  f.respond(async () => ({ models: [row('gemini-4-neon'), row('gemini-helium')], refreshMessage: '同步完成', refreshOk: true }));
  await f.$('modelsRefresh').handlers.click();
  assert.equal(f.requests[0].path, '/__ggw/models/refresh');
  assert.equal(f.requests[0].options.method, 'POST');
  assert.deepEqual(f.$('liveModelsChoices').querySelectorAll().map(i => [i.value,i.checked]), [['gemini-4-neon',false],['gemini-helium',true]]);
  assert.equal(f.$('modelsSource').textContent, '同步完成');
});

test('bulk actions only affect their own model group and save the exact API IDs', async () => {
  const f = fixture();
  const model = (baseId, fakeStream, selected) => ({ id: fakeStream ? '假流式-' + baseId : baseId, baseId, fakeStream, selected, available: true });
  const h = 'gemini-4-hydrogen', c = 'gemini-4-carbon';
  f.context.renderModelChoices({ usesDefaults: false, models: [
    model(h, true, true), model(c, true, false), model(h, false, false), model(c, false, true),
  ] });
  const inputs = (group) => f.$(group + 'Choices').querySelectorAll('input[type=checkbox]');
  const selected = (index) => Array.from(f.requests[index].options.body.selected);
  assert.deepEqual(inputs('fakeModels').map((input) => input.value), ['假流式-' + h, '假流式-' + c]);
  assert.deepEqual(inputs('liveModels').map((input) => input.value), [h, c]);
  assert.match(f.$('modelSummary').textContent, /2 \/ 4/);
  assert.equal(f.$('fakeModelsCount').textContent, '1 / 2');
  assert.equal(f.$('liveModelsCount').textContent, '1 / 2');

  f.$('liveModelsNone').handlers.click();
  await f.context.saveModels();
  assert.equal(f.requests[0].path, '/__ggw/models');
  assert.deepEqual(selected(0), ['假流式-' + h]);

  f.$('liveModelsAll').handlers.click();
  f.$('fakeModelsNone').handlers.click();
  await f.context.saveModels();
  assert.deepEqual(selected(1), [h, c]);

  f.$('fakeModelsAll').handlers.click();
  await f.context.saveModels();
  assert.deepEqual(selected(2), ['假流式-' + h, '假流式-' + c, h, c]);
  assert.match(f.$('modelSummary').textContent, /4 \/ 4/);
});

test('a status read started before deletion cannot repaint the removed account', async () => {
  const f = fixture();
  const start = html.indexOf('    async function refreshStatus()');
  const end = html.indexOf('    async function refreshAccount(id)', start);
  assert.ok(start >= 0 && end > start);
  const errors = [];
  Object.assign(f.context, {
    replayPortUi: { revision: 0 }, liveProgress: { online: false }, phaseNames: {},
    setTimeout: () => 1, clearTimeout() {}, scheduleStatus() {}, renderReplayStatus() {},
    renderRegionPause() {}, renderConnectionAddress() {}, renderReplayPort() {},
    refreshRecordsForVersion() {}, refreshDiagnosticsForVersion() {}, count: String,
    errorAt(_id, message) { if (message) errors.push(message); },
  });
  vm.runInContext(html.slice(start, end), f.context);
  f.render([account]); f.confirm(true);
  const status = [];
  f.respond((path) => path === '/__ggw/status' ? new Promise((resolve) => status.push(resolve)) : {});
  const pending = f.context.refreshStatus();
  await f.context.deleteAccount(account.id);
  status[0]({ accounts: [account] }); await pending;
  assert.doesNotMatch(f.text(), /虚构账号/);
  assert.equal(status.length, 2);
  status[1]({ accounts: [] }); await new Promise((resolve) => setImmediate(resolve));
  assert.equal(f.$('availableCount').textContent, '0');
  assert.equal(f.$('accountSummary').textContent, '0 个账号'); assert.deepEqual(errors, []);
});
