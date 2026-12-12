import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)?.[1];
assert.ok(script);
const start = script.indexOf('    function refreshDiagnosticsForVersion');
const end = script.indexOf('    async function refreshResults', start);
assert.ok(start >= 0 && end > start);

function fixture() {
  const elements = new Map(); const calls = []; const copied = []; const saved = [];
  function element(tag = 'div') {
    return { tag, children: [], handlers: {}, dataset: {}, hidden: false, disabled: false, textContent: '',
      append(...items) { this.children.push(...items); }, replaceChildren(...items) { this.children = [...items]; },
      addEventListener(type, callback) { this.handlers[type] = callback; }, setAttribute() {},
    };
  }
  const $ = (id) => { if (!elements.has(id)) elements.set(id, element()); return elements.get(id); };
  const state = { diagnosticsBusy: false, diagnosticsPage: 1, diagnosticsTotalPages: 1, diagnosticsVersion: null, automaticDiagnostics: null };
  const diagnostic = { id: 'synthetic-id', operation: 'ListModels', time: '2026-12-09T00:00:00Z', httpStatus: 403,
    bodyDisposition: '脱敏', rawResponse: null, localNote: '加载中' };
  const context = vm.createContext({ $, state, document: { hidden: false }, AbortController, setTimeout, clearTimeout, Number, String, JSON, encodeURIComponent,
    node(tag, className, text) { const item = element(tag); item.className = className; if (text !== undefined) item.textContent = String(text); return item; },
    dateLabel: (value) => value, copyText: async (value) => copied.push(value), saveText: (...args) => saved.push(args),
    showMessage() {}, errorAt(id, message = '') { $(id).textContent = message; $(id).hidden = !message; },
    api: async (path) => { calls.push(path); return path.includes('/diagnostics/') ? { ...diagnostic, rawResponse: '{"error":"Google original"}', localNote: '分类为权限错误' } :
      { records: [{ ...diagnostic }], page: 1, totalPages: 1, total: 1, version: 'v1' }; },
  });
  vm.runInContext(script.slice(start, end), context);
  return { $, state, calls, copied, saved, context };
}

test('diagnostics list omits bodies, expands the Google response beside local handling, and supports copy/save', async () => {
  const f = fixture();
  await f.context.refreshDiagnostics();
  const list = f.$('diagnosticsList'); const article = list.children[0];
  assert.equal(article.tag, 'article');
  assert.equal(article.children[0].children[0].children[0].textContent, '模型目录 · HTTP 403');
  const body = article.children[1]; assert.equal(body.hidden, true);
  const actions = article.children[0].children[1];
  const copy = actions.children[0]; const save = actions.children[1]; const toggle = actions.children[2];
  assert.equal(copy.disabled, false);
  await toggle.handlers.click();
  assert.equal(body.hidden, false);
  assert.equal(body.children[0].textContent, '{"error":"Google original"}');
  assert.equal(body.children[1].textContent, '分类为权限错误');
  await copy.handlers.click(); assert.deepEqual(f.copied, ['{"error":"Google original"}']);
  await save.handlers.click(); assert.equal(f.saved.length, 1); assert.match(f.saved[0][2], /Google original/);
  assert.equal(f.calls.filter((path) => path.includes('/diagnostics/')).length, 3);
});

test('diagnostics refresh automatically only while the panel is open', async () => {
  const f = fixture();
  f.$('diagnosticsPanel').open = false;
  f.context.refreshDiagnosticsForVersion('v1');
  await Promise.resolve();
  assert.equal(f.calls.length, 0);
  f.$('diagnosticsPanel').open = true;
  f.context.refreshDiagnosticsForVersion('v1');
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(f.calls[0], '/__ggw/diagnostics?page=1');
});

test('pagination unlocks in each direction when a diagnostics request completes', async () => {
  const f = fixture();
  f.context.api = async (path) => ({ records: [{ id: 'sample' }], page: Number(path.split('=').at(-1)), totalPages: 2, total: 11 });
  await f.context.refreshDiagnostics(1);
  assert.equal(f.$('previousDiagnostics').disabled, true);
  assert.equal(f.$('nextDiagnostics').disabled, false);
  await f.context.refreshDiagnostics(2);
  assert.equal(f.$('previousDiagnostics').disabled, false);
  assert.equal(f.$('nextDiagnostics').disabled, true);
});
