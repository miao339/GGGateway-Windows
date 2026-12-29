import { test } from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';

const html = readFileSync(new URL('../../main/resources/windows-management.html', import.meta.url), 'utf8');
const script = html.split('// portable-updates:start')[1].split('// portable-updates:end')[0];
const base = { current:'v0.4.4', latest:'v0.4.5', supported:true, available:true, busy:false, phase:'available' };
const wait = () => new Promise(resolve => setImmediate(resolve));

async function page(states, store = new Map()) {
  const nodes = {}, calls = [];
  let tick, reloads = 0;
  const $ = id => nodes[id] ||= {
    dataset:{}, open:false, events:{},
    showModal(){ this.open = true; }, close(){ this.open = false; },
    addEventListener(type, fn){ this.events[type] = fn; },
    click(){ if (!this.disabled) this.events.click(); },
  };
  const context = {
    $, document:{ querySelector:() => null }, window:{ addEventListener(){} },
    location:{ reload(){ ++reloads; } },
    localStorage:{ setItem:(k,v) => store.set(k,v), getItem:k => store.get(k) },
    setTimeout: fn => { tick = fn; return 1; }, clearTimeout: () => { tick = null; },
    api:async (path, options) => {
      calls.push([path, options]);
      const state = states.shift();
      if (!state || state instanceof Error) throw state ?? Error('Unexpected request');
      return { ...base, ...state };
    },
  };
  vm.runInNewContext(script + '\nbindPortableUpdates();', context);
  await wait();
  return { $, calls, reloads:() => reloads, poll:async () => { tick(); await wait(); } };
}

test('only a newer stable release prompts; no update downloads on startup', async () => {
  for (const phase of ['unsupported', 'failed', 'current']) {
    const p = await page([{ phase, available:false }]);
    assert.equal(p.$('updateDialog').open, false);
    assert.deepEqual(p.calls.map(([path]) => path), ['/__ggw/update/check']);
  }
  const p = await page([{phase:'checking', available:false}, {}]);
  await p.poll();
  assert.equal(p.$('updateDialog').open, true);
  assert.equal(p.$('updateAction').textContent, '安装并重启');
  assert.equal(p.$('updateNotes').href, 'https://github.com/miao339/GGGateway-Windows/releases/tag/v0.4.5');
});

test('today snooze persists in this browser, manual access works, older date expires', async () => {
  const store = new Map();
  const p = await page([{}], store);
  p.$('updateDismiss').click();
  assert.equal(p.$('updateDialog').open, false);
  const next = await page([{}, {}], store);
  assert.equal(next.$('updateDialog').open, false);
  next.$('updateButton').click();
  await wait();
  assert.equal(next.$('updateDialog').open, true);
  store.set('gggateway.update.snooze', '2000-1-1');
  assert.equal((await page([{}], store)).$('updateDialog').open, true);
});

test('busy disables install, exact tag submitted once, reload only after confirmed restart', async () => {
  const p = await page([{busy:true}, {}, {phase:'downloading'}, new Error('restarting'), {current:'v0.4.5',phase:'idle'}]);
  assert.equal(p.$('updateAction').disabled, true);
  await p.poll();
  p.$('updateAction').click();
  p.$('updateAction').click();
  await wait();
  const requests = p.calls.filter(([path]) => path.endsWith('/install'));
  assert.equal(requests.length, 1);
  assert.equal(JSON.stringify(requests[0][1].body), '{"version":"v0.4.5"}');
  await p.poll();
  assert.equal(p.reloads(), 0);
  await p.poll();
  assert.equal(p.reloads(), 1);
});

test('failed install stays on the same page and offers a fresh check', async () => {
  const p = await page([{}, {phase:'downloading'}, {phase:'failed', message:'保留原版'}]);
  p.$('updateAction').click();
  await wait();
  await p.poll();
  assert.equal(p.$('updateNotice').textContent, '保留原版');
  assert.equal(p.$('updateAction').textContent, '重新检查');
  assert.equal(p.reloads(), 0);
});
