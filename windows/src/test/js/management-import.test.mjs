import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
const start = html.indexOf('    function parseImportCookie(');
const end = html.indexOf('    function pausePageRefresh()', start);
assert.ok(start >= 0 && end > start, 'Account import helpers must exist');
const source = html.slice(start, end);
const ua = 'Synthetic-UA/1.0';
const cookies = [{ name: 'SID', value: 'synthetic-only', domain: '.example.test', path: '/path', secure: true }];
const json = JSON.stringify(cookies);
function fixture(requestError, reply) {
  const elements = new Map(); const requests = []; const dialogs = []; const messages = [];
  const $ = (id) => {
    if (!elements.has(id)) elements.set(id, { value: '', validity: '', textContent: '', handlers: {},
      addEventListener(type, handler) { this.handlers[type] = handler; },
      setCustomValidity(message) { this.validity = message; },
      setAttribute() {}, removeAttribute() {},
    });
    return elements.get(id);
  };
  const form = $('importForm'); $('authUser').value = '0'; $('accountLabel').value = 'Synthetic account';
  const inputs = ['cookieText', 'authUser', 'accountLabel'].map($);
  form.querySelectorAll = () => inputs;
  form.reportValidity = () => inputs.every((input) => !input.validity && input.value.trim());
  const context = vm.createContext({ $, state: { importBusy: false },
    api: async (path, options) => {
      requests.push({ path, body: { ...options.body } });
      if (requestError) throw requestError;
      return reply;
    },
    showMessage(message) { messages.push(message); }, showGoogleError(original, note) { dialogs.push({ original, note }); },
    errorAt() {}, refreshStatus: async () => {},
    get navigator() { throw new Error('Browser UA fallback is forbidden'); },
  });
  vm.runInContext(source, context);
  return { $, requests, dialogs, messages, parse: (text) => context.parseImportCookie(text),
    cookie(text) { $('cookieText').value = text; $('cookieText').handlers.input(); },
    submit() { return form.handlers.submit({ preventDefault() {} }); },
  };
}
test('Cookie-Editor arrays retain domain and path without any accompanying metadata', () => {
  assert.deepEqual(JSON.parse(fixture().parse(json)), cookies);
});
test('legacy metadata wrappers retain only their cookie payload', () => {
  const f = fixture();
  for (const key of ['userAgent', 'user_agent', 'User-Agent']) {
    assert.deepEqual(JSON.parse(f.parse(JSON.stringify({ cookies, [key]: ua }))), cookies);
  }
  assert.equal(f.parse(JSON.stringify({ cookieText: 'SID=synthetic-only', userAgent: ua })), 'SID=synthetic-only');
});
test('HTTP headers and headers objects or strings extract only Cookie', () => {
  const f = fixture(); const headers = 'Accept: */*\r\nuSeR-aGeNt: ' + ua + '\r\nCOOKIE: SID=synthetic-only; theme=blue';
  for (const text of [headers, JSON.stringify({ headers }), JSON.stringify({ headers: { 'User-Agent': ua, Cookie: 'SID=synthetic-only; theme=blue', Accept: '*/*' } })]) {
    assert.equal(f.parse(text), 'SID=synthetic-only; theme=blue');
  }
  assert.equal(f.parse(JSON.stringify({ headers: { 'User-Agent': ua } })), '');
  assert.equal(f.parse('User-Agent: ' + ua), '');
});
test('plain strings, Netscape exports and direct JSON cookie maps reach the cookie parser unchanged', () => {
  const f = fixture();
  for (const raw of [
    'SID=synthetic-only; User-Agent=not-metadata',
    '# Netscape HTTP Cookie File\n.example.test\tTRUE\t/path\tTRUE\t0\tUser-Agent\tsynthetic-only',
    JSON.stringify({ SAPISID: 'synthetic-only' }),
  ]) {
    assert.equal(f.parse(raw), raw);
  }
});
test('account import exposes no user-agent field and submits Cookie alone with the account defaults', async () => {
  assert.doesNotMatch(html, /user.?agent/i);
  const f = fixture();
  f.cookie(json); await f.submit();
  assert.deepEqual(f.requests, [{
    path: '/__ggw/accounts/import',
    body: { cookieText: json, label: 'Synthetic account', authUser: 0 },
  }]);
  assert.equal(f.$('cookieText').value, '');
});
test('a missing Cookie blocks submission, and a failed import clears the pasted material', async () => {
  const f = fixture(new Error('synthetic import failure'));
  f.cookie(''); await f.submit(); assert.equal(f.requests.length, 0);
  f.cookie('User-Agent: ' + ua); await f.submit(); assert.equal(f.requests.length, 0);
  f.cookie(json); await f.submit();
  assert.equal(f.requests.length, 1);
  assert.equal(f.$('cookieText').value, '');
});

test('import displays the Google response for both page rejection and a saved account whose directory failed', async () => {
  const original = { httpStatus: 403, status: 'PERMISSION_DENIED', message: 'Synthetic Google refusal' };
  const note = '账号已保存，模型目录尚未更新。';
  const saved = fixture(null, { directoryLoaded: false, googleError: original, localNote: note });
  saved.cookie(json); await saved.submit();
  assert.deepEqual(saved.dialogs, [{ original, note }]); assert.deepEqual(saved.messages, []);
  const beforeSave = fixture(Object.assign(new Error('账号页面检查失败'), { googleError: original }));
  beforeSave.cookie(json); await beforeSave.submit();
  assert.deepEqual(beforeSave.dialogs, [{ original, note: '账号页面检查失败' }]);
  assert.deepEqual(beforeSave.messages, []);
});
