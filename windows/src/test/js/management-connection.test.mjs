import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
const start = html.indexOf('// connection-management:start');
const end = html.indexOf('// connection-management:end', start);
assert.ok(start >= 0 && end > start);
const source = html.slice(start, end);

const origin = 'http://127.0.0.1:21234';
const connection = { baseUrl: origin + '/v1', apiKey: 'synthetic-key', keyRequired: true };

test('replay port edits and revocation survive stale status replies and never fetch a key', async () => {
  const f = fixture();
  f.open();
  const input = f.$('replayPortInput');
  const form = f.$('replayPortForm');
  form.reportValidity = () => true;
  f.respond(async (_path, { body }) => ({ port: body.port }));

  f.context.renderReplayPort(18081, 0);
  assert.equal(input.value, '18081');
  input.value = '8123';
  input.handlers.input();
  f.context.renderReplayPort(18081, 0);
  assert.equal(input.value, '8123');
  await form.handlers.submit({ preventDefault() {} });
  f.context.renderReplayPort(18081, 0);
  assert.equal(input.value, '8123');
  input.value = '';
  input.handlers.input();
  await form.handlers.submit({ preventDefault() {} });
  assert.deepEqual(f.requests.map(({ path }) => path), Array(2).fill('/__ggw/connection/replay-port'));
  assert.deepEqual(f.requests.map(({ options }) => options.body.port), [8123, null]);
});

function fixture() {
  const elements = new Map();
  const handlers = {};
  const requests = [];
  const messages = [];
  let respond = async () => connection;
  const document = { hidden: false, addEventListener(type, callback) { handlers[type] = callback; } };
  const navigator = {};
  const initiallyHidden = new Set(['connectionKeyStatus', 'connectionInfo', 'copyKey', 'hideConnection', 'connectionKeyForm', 'connectionError']);
  function $(id) {
    if (!elements.has(id)) elements.set(id, {
      dataset: {}, handlers: {}, disabled: false, hidden: initiallyHidden.has(id), open: false, textContent: '', value: '',
      addEventListener(type, callback) { this.handlers[type] = callback; },
      focus() { document.activeElement = this; },
      showModal() { this.open = true; },
      close() { this.open = false; this.handlers.close?.(); },
      select() {},
      setSelectionRange() {},
    });
    return elements.get(id);
  }
  const context = vm.createContext({
    $, document, navigator, AbortController, location: { origin },
    window: { addEventListener(type, callback) { handlers[type] = callback; } },
    api: async (path, options) => { requests.push({ path, options }); return respond(path, options); },
    showMessage(message) { messages.push(message); },
    errorAt(id, message = '') { $(id).textContent = message; $(id).hidden = !message; },
  });
  vm.runInContext(source, context);
  return {
    $, context, document, navigator, handlers, requests, messages,
    respond(handler) { respond = handler; },
    open(value = true) { $('connectionPanel').open = value; $('connectionPanel').handlers.toggle(); },
    click(id) { return $(id).handlers.click(); },
    type(value) { $('connectionKeyInput').value = value; $('connectionKeyInput').handlers.input(); },
  };
}

test('the address uses the page or status URL and opening the panel does not fetch a key', async () => {
  const f = fixture();
  assert.doesNotMatch(html, /本地候选版/);
  assert.equal(f.$('baseUrl').textContent, origin + '/v1');
  assert.equal(f.$('connectionUrl').textContent, origin + '/v1');
  f.context.renderConnectionAddress('http://localhost:21234/v1');
  assert.equal(f.$('connectionUrl').textContent, 'http://localhost:21234/v1');
  f.open();
  assert.equal(f.requests.length, 0);
  assert.equal(f.$('connectionKey').textContent, '');
  await f.click('showConnection');
  assert.equal(f.requests[0].path, '/__ggw/connection');
  assert.equal(f.$('connectionKey').textContent, connection.apiKey);
  assert.equal(f.$('connectionInfo').hidden, false);
  f.click('hideConnection');
  assert.equal(f.$('connectionKey').textContent, '');
  assert.equal(f.$('connectionInfo').hidden, true);
  assert.equal(f.$('connectionUrl').textContent, connection.baseUrl);
});

test('the password editor saves the new key without fetching or redisplaying it', async () => {
  const f = fixture();
  assert.match(html, /id="connectionKeyInput" type="password"/);
  f.open();
  f.click('editConnectionKey');
  assert.equal(f.$('connectionKeyForm').hidden, false);
  assert.equal(f.$('connectionKeyInput').value, '');
  assert.equal(f.requests.length, 0);
  f.type('synthetic-replacement');
  assert.equal(f.$('saveConnectionKey').textContent, '保存密钥');
  f.respond(async () => ({ saved: true, keyRequired: true }));
  await f.click('saveConnectionKey');
  assert.deepEqual(f.requests.map(({ path }) => path), ['/__ggw/connection/key']);
  assert.equal(f.requests[0].options.method, 'POST');
  assert.equal(f.requests[0].options.body.apiKey, 'synthetic-replacement');
  assert.equal(f.$('connectionKeyInput').value, '');
  assert.equal(f.$('connectionKey').textContent, '');
  assert.equal(f.$('connectionKeyForm').hidden, true);
});

test('clearing the key requires using the explicit blank action', async () => {
  const f = fixture();
  f.open();
  f.click('editConnectionKey');
  assert.equal(f.$('saveConnectionKey').textContent, '留空并保存');
  f.$('connectionKeyForm').handlers.submit({ preventDefault() {} });
  f.type('   ');
  assert.equal(f.$('saveConnectionKey').textContent, '留空并保存');
  f.$('connectionKeyForm').handlers.submit({ preventDefault() {} });
  f.click('cancelConnectionKey');
  assert.equal(f.requests.length, 0);
  f.click('editConnectionKey');
  f.respond(async (path) => path.endsWith('/key') ? { saved: true, keyRequired: false } : { ...connection, apiKey: '', keyRequired: false });
  await f.click('saveConnectionKey');
  assert.equal(f.requests[0].options.body.apiKey, '');
  assert.match(f.$('connectionKeyStatus').textContent, /无需 API Key.*酒馆可任填/);
  await f.click('showConnection');
  assert.equal(f.$('connectionInfo').hidden, true);
  assert.equal(f.$('copyKey').hidden, true);
});

test('collapse clears a draft and leaving the tab discards a pending reveal', async () => {
  const f = fixture();
  f.open();
  f.click('editConnectionKey');
  f.type('synthetic-unsaved');
  f.open(false);
  assert.equal(f.$('connectionKeyInput').value, '');
  assert.equal(f.$('connectionKeyForm').hidden, true);
  f.open();
  let finishReveal;
  f.respond(() => new Promise((resolve) => { finishReveal = resolve; }));
  const pending = f.click('showConnection');
  f.document.hidden = true;
  f.handlers.visibilitychange();
  finishReveal(connection);
  await pending;
  assert.equal(f.requests[0].options.signal.aborted, true);
  assert.equal(f.$('connectionKey').textContent, '');
  assert.equal(f.$('connectionInfo').hidden, true);
});

test('a key in the clipboard fallback disappears on pagehide and delayed failures stay hidden', async () => {
  const f = fixture();
  f.open();
  await f.click('showConnection');
  await f.click('copyKey');
  assert.equal(f.$('fallbackText').value, connection.apiKey);
  f.handlers.pagehide();
  assert.equal(f.$('fallbackText').value, '');
  assert.equal(f.$('copyFallback').open, false);
  f.document.hidden = false;
  await f.click('showConnection');
  let failCopy;
  f.navigator.clipboard = { writeText: () => new Promise((_, reject) => { failCopy = reject; }) };
  const pending = f.click('copyKey');
  f.document.hidden = true;
  f.handlers.visibilitychange();
  failCopy(new Error('synthetic clipboard failure'));
  await pending;
  assert.equal(f.$('fallbackText').value, '');
  assert.equal(f.$('copyFallback').open, false);
});
