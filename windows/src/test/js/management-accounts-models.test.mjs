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
    setInterval(fn) { listeners.tick = fn; return 1; }, clearInterval() { delete listeners.tick; },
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
test('request 401 and unavailable rotation are shown independently of confirmed login loss', () => {
  const f=fixture();
  f.render([{...account, generationAuthFailed:true, rotationReadiness:'missing'}]);
  assert.match(f.text(),/401.*尚未确认.*缺少轮换资料/); assert.doesNotMatch(f.text(),/需要重新登录/);
  f.render([{...account, generationAuthFailed:true, loginRequired:true, available:false}]);
  assert.match(f.text(),/需要重新登录/); assert.doesNotMatch(f.text(),/尚未确认/);
  f.context.renderMaintenance({enabled:true,cycles:153,rotationsSucceeded:0,skippedNoSeed:458,failures:0});
  assert.match(f.$('maintenanceSummary').textContent,/153 轮.*成功 0 次.*跳过 458 次.*失败 0 次/);
});
test('verification opens only the fixed Studio link and confirmation is separate from normal refresh', async () => {
  const f = fixture();
  f.render([{ ...account, available: false, verificationRequired: true }]);
  const item = f.$('accounts').children[0], [link, copy] = item.children[2].children[2].children;
  assert.match(f.text(), /待验证.*已验证，刷新.*核对邮箱/);
  assert.doesNotMatch(f.text(), /清除冷却|可用/);
  assert.equal(link.href, 'https://aistudio.google.com/verify-account');
  assert.equal(link.target, '_blank'); assert.equal(link.rel, 'noopener noreferrer');
  let copied; f.context.copyText = (value) => { copied = value; };
  copy.handlers.click(); assert.equal(copied, link.href);
  assert.equal(f.requests.length, 0);
  vm.runInContext(html.match(/    async function refreshAccount\(id\) \{[\s\S]*?\n    \}/)[0], f.context);
  await item.children[1].children[1].children[0].handlers.click();
  assert.equal(f.requests[0].path, '/__ggw/accounts/synthetic-one/refresh?verified=1');
  assert.equal(f.requests[0].options.method, 'POST');
});
test('cooldown button targets one active model and leaves verification and other models alone', async () => {
  const f = fixture(), until = Date.now() + 85_000;
  const first = {model: 'gemini-4-carbon', until, reason: '请求过快 (HTTP 429)'};
  f.render([{ ...account, verificationRequired: true, available: false, cooldowns: [
    first, { model: 'other', until, reason: 'HTTP 503' }, { model: 'expired', until: 1 }] }]);
  assert.match(f.text(), /待验证.*gemini-4-carbon.*HTTP 429.*剩余 1 分.*清除冷却/);
  assert.doesNotMatch(f.text(), /expired/);
  const button = f.$('accounts').children[0].children[3].children[2].children[1];
  await button.handlers.click();
  assert.equal(f.requests.length, 1);
  const {path, options} = f.requests[0];
  assert.equal(path, '/__ggw/accounts/synthetic-one/clear-cooldown');
  assert.equal(options.method, 'POST');
  assert.deepEqual({...options.body}, { model:first.model, until });
  assert.match(f.text(), /待验证.*other.*HTTP 503/); assert.doesNotMatch(f.text(), /carbon/);
});
test('cooldowns expire locally and a rejected reset does not remove the current one', async () => {
  const f = fixture(), until = Date.now() + 90_000;
  const entry = {model: 'carbon', until, reason: 'HTTP 429'};
  f.render([{...account, cooldowns:[entry]}]);
  f.respond(async () => { throw Error('conflict'); });
  await f.context.clearCooldown(account.id, entry);
  assert.match(f.text(), /模型冷却中.*HTTP 429/);
  f.context.Date = { now: () => until }; f.listeners.tick();
  assert.match(f.text(), /可用/); assert.doesNotMatch(f.text(), /冷却中|剩余|清除冷却/);
  assert.equal(resetButton(f).disabled, true);
  assert.equal(f.listeners.tick, undefined);
});
function resetButton(f, index = 0) {
  const top = f.$('accounts').children[index].children[0];
  return top.children.find((child) => child.className.includes('account-reset'));
}
test('account reset always shows its idle state and cannot submit an expired or busy row', async () => {
  const f = fixture();
  f.render([account]);
  const idle = resetButton(f);
  assert.equal(idle.textContent, '重置冷却'); assert.equal(idle.disabled, true);
  assert.match(idle.title, /暂无本地冷却/);
  await idle.handlers.click();
  const model = {model: 'm', until: Date.now()+15000};
  f.render([{...account, editing:true, cooldowns:[model]}]);
  assert(resetButton(f).disabled); await resetButton(f).handlers.click();
  f.render([{...account, cooldowns:[model]}]);
  const stale = resetButton(f);
  assert(!stale.disabled);
  f.context.Date = { now: () => model.until + 1 };
  await stale.handlers.click();
  assert.equal(f.requests.length,0);
});
test('reset clears only displayed local cooldowns of one account, including a global wait, without replay', async () => {
  const f=fixture(), until=Date.now()+85000;
  const model={model:'gemini-4-hydrogen',until}, global={model:'',until:until+1};
  const other={...account,id:'other',cooldowns:[model]};
  f.render([{...account, cooldowns:[model,global,{model:'expired',until:1}]}, other]);
  const button=resetButton(f);
  assert(!button.disabled); assert.match(button.title,/2 项/);
  const pending=button.handlers.click();
  assert(resetButton(f).disabled);
  await button.handlers.click(); await pending;
  assert.deepEqual(f.requests.map(r=>({...r.options.body})),[model,global]);
  assert(f.requests.every(r=>r.options.method==='POST' && r.path==='/__ggw/accounts/synthetic-one/clear-cooldown'));
  assert(resetButton(f).disabled); assert(!resetButton(f,1).disabled);
});
test('account reset leaves later limits alone and reports a partial failure without extra attempts', async () => {
  const f=fixture(), until=Date.now()+85000, model={model:'a',until}, second={model:'b',until}, third={model:'c',until};
  const row={...account,cooldowns:[model,second,third]};
  f.render([row]); const oldButton=resetButton(f);
  f.render([{...account, cooldowns:[{...model,until:until+1},second,third]}]);
  await oldButton.handlers.click(); assert.equal(f.requests.length,0);
  f.render([row]);
  let msg;
  f.context.showMessage=(t,k)=>{msg={t,k}};
  f.respond(async (_path,{body})=>{
    if(body.model==='b') throw Error('busy');
    f.render([{...account,cooldowns:[{...model,until:until+1},second,third]}]);
  });
  await resetButton(f).handlers.click();
  assert.deepEqual(f.requests.map(r=>r.options.body.model),['a','b']);
  assert.equal(msg.k,'error'); assert.match(msg.t,/已清除 1 项.*busy/);
  assert.match(resetButton(f).title,/3 项/);
  assert(!resetButton(f).disabled);
});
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
