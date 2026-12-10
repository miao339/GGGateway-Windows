import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';
import test from 'node:test';
import { assertCapabilities, checkedBaseUrl, createReplayController, createReplayProvider, fetchResults, normalizeCustomRequest } from './index.js';

const root = fileURLToPath(new URL('.', import.meta.url));
const checkout = process.env.SILLYTAVERN_ROOT;
if (!checkout) throw new Error('Set SILLYTAVERN_ROOT to a SillyTavern 1.19.1 checkout.');
const preparation = spawnSync('python', [root + 'prepare-core-patch.py', '--source-root', checkout, '--patched-json'], {
    encoding: 'utf8', maxBuffer: 8 * 1024 * 1024,
});
if (preparation.error) throw preparation.error;
assert.equal(preparation.status, 0, preparation.stderr.trim() || 'Pinned source verification failed');
const sources = JSON.parse(preparation.stdout);
const script = sources['public/script.js'];
const openai = sources['public/scripts/openai.js'];
const contextSource = sources['public/scripts/st-context.js'];
const { resolve: checkoutPath } = await import('node:path');
const localRequire = createRequire(checkoutPath(checkout, 'package.json'));
const installedYaml = localRequire('yaml');
const browserYaml = await import(pathToFileURL(checkoutPath(checkout, 'node_modules/yaml/browser/index.js')).href);

function extract(source, start, next) {
    const begin = source.indexOf(start);
    const end = source.indexOf(next, begin + start.length);
    assert.ok(begin >= 0 && end > begin, 'Pinned function boundaries must be present');
    return source.slice(begin, end).trim().replace(/^export /, '');
}
const sendSource = extract(openai, 'async function sendOpenAIRequest(', '\n/**\n * Extracts the reply');
const autoContinueSource = extract(script, 'export function triggerAutoContinue(', '\nexport function getBiasStrings(');
const nonstreamSource = extract(script, 'export async function sendGenerationRequest(', '\n/**\n * Sends a streaming request');
const streamSource = extract(script, 'export async function sendStreamingRequest(', '\n/**\n');
const generateSource = extract(script, 'export async function Generate(', '\n//MARK: Generate() ends');

function jsonResponse(marker = 'synthetic-result') {
    return new Response(JSON.stringify({ choices: [{ index: 0, message: { content: marker } }] }), {
        headers: { 'Content-Type': 'application/json' },
    });
}
function gatewayResponse(url, marker = 'synthetic-result') {
    return url.endsWith('/prepare')
        ? new Response(JSON.stringify({ ticket: 'synthetic-one-use-ticket' }), { headers: { 'Content-Type': 'application/json' } })
        : jsonResponse(marker);
}

function events() {
    const listeners = new Map();
    return {
        on(key, callback) { if (!listeners.has(key)) listeners.set(key, new Set()); listeners.get(key).add(callback); },
        removeListener(key, callback) { listeners.get(key)?.delete(callback); },
        emit(key) { for (const callback of listeners.get(key) ?? []) callback(); },
        size(key) { return listeners.get(key)?.size ?? 0; },
    };
}

function syntheticContext() {
    return {
        responseProviderCapabilities: { version: 1 }, mainApi: 'openai',
        chatCompletionSettings: { chat_completion_source: 'custom' },
        characterId: 0, characters: [{ avatar: 'synthetic-character.png' }],
        chatId: 'synthetic-chat', groupId: null, isGenerating: () => false,
        generate: async () => {}, eventSource: events(), eventTypes: { CHAT_CHANGED: 'synthetic-chat-changed' },
    };
}
const scope = Object.freeze({ chatId: 'synthetic-chat', characterAvatar: 'synthetic-character.png', groupId: '', turnId: 'synthetic-turn' });
const request = Object.freeze({ type: 'normal', stream: false, model: 'synthetic-model', messages: [], chat_completion_source: 'custom' });

function providerOptions(context, fetchImpl) {
    return { baseUrl: 'http://127.0.0.1:2333', apiKey: 'synthetic-local-key', resultId: 'synthetic-result-id', model: 'synthetic-model',
        operationId: 'synthetic-operation', scope, getContext: () => context, fetchImpl };
}

function transport(primaryFetch) {
    const dependencies = {
        oai_settings: { chat_completion_source: 'custom' }, chat_completion_sources: { CUSTOM: 'custom' },
        getChatCompletionModel: () => 'synthetic-model',
        createGenerationParameters: async (_settings, model, type, messages) => ({
            generate_data: { ...request, type, model, messages }, stream: false, canMultiSwipe: false,
        }),
        eventSource: { emit: async () => {} }, event_types: { CHAT_COMPLETION_SETTINGS_READY: 'synthetic-ready' },
        fetch: primaryFetch, getRequestHeaders: () => ({ 'Content-Type': 'application/json' }),
        checkQuotaError: () => {}, checkModerationError: () => {}, parseChatCompletionLogprobs: () => null,
        saveLogprobsForActiveMessage: () => {}, delay: () => Promise.resolve(),
    };
    return new Function(...Object.keys(dependencies), sendSource + '\nreturn sendOpenAIRequest;')(...Object.values(dependencies));
}

test('all three in-memory patched public modules parse; no installed source is written', () => {
    for (const source of Object.values(sources)) {
        const syntax = spawnSync(process.execPath, ['--input-type=module', '--check'], { input: source, encoding: 'utf8' });
        assert.equal(syntax.status, 0, syntax.stderr);
    }
    const hashes = JSON.parse(readFileSync(root + 'source-hashes.json', 'utf8'));
    assert.equal(Object.keys(hashes.sha256).length, 3);
    assert.ok(contextSource.includes('responseProviderCapabilities: Object.freeze({ version: 1'));
});

test('concurrent quiet request stays on its normal fetch and cannot consume the selected result', async () => {
    const context = syntheticContext();
    const replayCalls = [];
    const primaryCalls = [];
    const provider = createReplayProvider(providerOptions(context, async (url, init) => {
        replayCalls.push({ url, init }); return gatewayResponse(url, 'synthetic-replay-only');
    }));
    const send = transport(async (url, init) => { primaryCalls.push({ url, init }); return jsonResponse('synthetic-background-only'); });
    const [replay, background] = await Promise.all([
        send('normal', [], new AbortController().signal, { responseProvider: provider }),
        send('quiet', [], new AbortController().signal),
    ]);
    assert.equal(replay.choices[0].message.content, 'synthetic-replay-only');
    assert.equal(background.choices[0].message.content, 'synthetic-background-only');
    assert.equal(replayCalls.length, 2); assert.equal(primaryCalls.length, 1);
    assert.equal(primaryCalls[0].url, '/api/backends/chat-completions/generate');
    const body = JSON.parse(replayCalls[0].init.body);
    assert.equal(body.resultId, 'synthetic-result-id'); assert.equal(body.operationId, 'synthetic-operation');
    assert.deepEqual(body.scope, scope); assert.equal(body.request.type, undefined);
    assert.equal(body.purpose, 'normal'); assert.equal(body.request.model, 'synthetic-model');
    assert.equal(replayCalls[0].url, 'http://127.0.0.1:2333/__ggw/replay/prepare');
    assert.equal(JSON.parse(replayCalls[1].init.body).ticket, 'synthetic-one-use-ticket');
    assert.equal(replayCalls[0].init.headers.Authorization, 'Bearer synthetic-local-key');
    provider.close();
});

test('scope mismatch fails before any fetch and never falls through to primary', async () => {
    const context = syntheticContext();
    let replayCalls = 0; let primaryCalls = 0;
    const provider = createReplayProvider(providerOptions(context, async () => { replayCalls++; return jsonResponse(); }));
    const send = transport(async () => { primaryCalls++; return jsonResponse(); });
    context.chatId = 'synthetic-other-chat';
    await assert.rejects(send('normal', [], undefined, { responseProvider: provider }), /REPLAY_CONTEXT_CHANGED/);
    assert.equal(replayCalls, 0); assert.equal(primaryCalls, 0); provider.close();
});

test('scope changed while awaiting replay rejects the response without a primary retry', async () => {
    const context = syntheticContext();
    let primaryCalls = 0;
    const provider = createReplayProvider(providerOptions(context, async () => {
        context.characters = [{ avatar: 'synthetic-other-character.png' }]; return jsonResponse();
    }));
    const send = transport(async () => { primaryCalls++; return jsonResponse(); });
    await assert.rejects(send('normal', [], undefined, { responseProvider: provider }), /REPLAY_CONTEXT_CHANGED/);
    assert.equal(primaryCalls, 0); provider.close();
});

test('a streaming body checks context before handing its next bytes to the host', async () => {
    const context = syntheticContext();
    const provider = createReplayProvider(providerOptions(context, async url => url.endsWith('/prepare') ? gatewayResponse(url)
        : new Response('data: [DONE]\n\n', { headers: { 'Content-Type': 'text/event-stream' } })));
    const response = await provider({ request: { ...request, stream: true }, depth: 0 });
    context.chatId = 'synthetic-other-chat';
    await assert.rejects(response.text(), /REPLAY_CONTEXT_CHANGED/); provider.close();
});

test('depth and second-use exhaustion never call either gateway replay or primary fetch again', async () => {
    const context = syntheticContext();
    let replayCalls = 0; let primaryCalls = 0;
    const provider = createReplayProvider(providerOptions(context, async url => { replayCalls++; return gatewayResponse(url); }));
    const send = transport(async () => { primaryCalls++; return jsonResponse(); });
    await assert.rejects(send('normal', [], undefined, { responseProvider: provider, depth: 1 }), /REPLAY_EXHAUSTED/);
    assert.equal(replayCalls, 0);
    await send('normal', [], undefined, { responseProvider: provider });
    await assert.rejects(send('normal', [], undefined, { responseProvider: provider }), /REPLAY_EXHAUSTED/);
    assert.equal(replayCalls, 2); assert.equal(primaryCalls, 0); provider.close();
});

test('prepare rejection never delivers a replay and never calls primary fetch', async () => {
    const context = syntheticContext(); const paths = []; let primaryCalls = 0;
    const provider = createReplayProvider(providerOptions(context, async url => {
        paths.push(url); return new Response('{"error":"synthetic-mismatch"}', { status: 409 });
    }));
    const send = transport(async () => { primaryCalls++; return jsonResponse(); });
    await assert.rejects(send('normal', [], undefined, { responseProvider: provider }), /REPLAY_PREPARE_REJECTED_409/);
    assert.deepEqual(paths, ['http://127.0.0.1:2333/__ggw/replay/prepare']);
    assert.equal(primaryCalls, 0); provider.close();
});

test('model mismatch rejects without changing selection; accepted requests project tools and JSON schema', async () => {
    const context = syntheticContext(); const payloads = [];
    const provider = createReplayProvider({ ...providerOptions(context, async (url, init) => {
        payloads.push(JSON.parse(init.body)); return gatewayResponse(url);
    }), model: 'synthetic-exact-recorded-model' });
    const sent = { ...request, model: 'synthetic-current-ui-model', tools: [{ type: 'function', function: {
        name: 'synthetic_function', parameters: { type: 'object', properties: { marker: { type: 'string' } } },
    } }], tool_choice: 'auto', json_schema: { name: 'synthetic_schema', value: { type: 'object' } } };
    await assert.rejects(provider({ request: sent, depth: 0 }), /REPLAY_MODEL_MISMATCH/);
    assert.equal(payloads.length, 0); assert.equal(sent.model, 'synthetic-current-ui-model');
    sent.model = 'synthetic-exact-recorded-model';
    const response = await provider({ request: sent, depth: 0 }); await response.text();
    assert.equal(payloads[0].request.model, 'synthetic-exact-recorded-model');
    assert.deepEqual(payloads[0].request.tools, sent.tools);
    assert.deepEqual(payloads[0].request.response_format, { type: 'json_schema', json_schema: {
        name: 'synthetic_schema', strict: true, schema: { type: 'object' },
    } });
    assert.equal(payloads[0].request.tool_choice, 'auto'); assert.equal(payloads[0].scope.groupId, '');
    assert.deepEqual(payloads[1], { ...payloads[0], ticket: 'synthetic-one-use-ticket' });
    assert.equal(sent.model, 'synthetic-exact-recorded-model'); provider.close();
});

test('normal calls and response-provider failure or invalid responses have no hidden fallback', async () => {
    let primaryCalls = 0;
    const send = transport(async () => { primaryCalls++; return jsonResponse('synthetic-normal'); });
    assert.equal((await send('quiet', [])).choices[0].message.content, 'synthetic-normal');
    await assert.rejects(send('normal', [], undefined, { responseProvider: async () => { throw new Error('synthetic-provider-failure'); } }), /synthetic-provider-failure/);
    await assert.rejects(send('normal', [], undefined, { responseProvider: async () => ({}) }), /invalid response/);
    await assert.rejects(send('normal', [], undefined, { responseProvider: 'synthetic-invalid-provider' }), /unavailable/);
    assert.equal(primaryCalls, 1);
});

test('both send wrappers forward exact provider and depth and reject a changed backend', async () => {
    for (const wrapperSource of [nonstreamSource, streamSource]) {
        const calls = [];
        const state = { main_api: 'openai', abortController: new AbortController(), streamingProcessor: { abortController: new AbortController() },
            sendOpenAIRequest: async (...args) => { calls.push(args); return 'synthetic-wrapper-reply'; } };
        const wrapperName = wrapperSource.includes('function sendStreamingRequest') ? 'sendStreamingRequest' : 'sendGenerationRequest';
        const make = () => new Function(...Object.keys(state), wrapperSource + '\nreturn ' + wrapperName + ';')(...Object.values(state));
        const provider = async () => jsonResponse();
        assert.equal(await make()('normal', { prompt: [] }, { responseProvider: provider, depth: 3 }), 'synthetic-wrapper-reply');
        assert.equal(calls[0][3].responseProvider, provider); assert.equal(calls[0][3].depth, 3);
        state.main_api = 'kobold';
        await assert.rejects(make()('normal', { prompt: [] }, { responseProvider: provider }), /backend changed/);
        assert.equal(calls.length, 1);
    }
});

test('automatic continuation passes the same closure with greater depth; ordinary continuation is unchanged', async () => {
    const calls = []; let normalClicks = 0;
    const auto = new Function('selected_group', 'shouldAutoContinue', 'Generate', '$', autoContinueSource + '\nreturn triggerAutoContinue;')(
        null, () => true, (...args) => { calls.push(args); return Promise.resolve('synthetic-continuation'); },
        () => ({ trigger: () => { normalClicks++; } }),
    );
    const provider = async () => jsonResponse();
    assert.equal(await auto('synthetic-chunk', false, { responseProvider: provider, depth: 2 }), 'synthetic-continuation');
    assert.equal(calls[0][0], 'continue'); assert.equal(calls[0][1].responseProvider, provider); assert.equal(calls[0][1].depth, 3);
    auto('synthetic-chunk', false); assert.equal(normalClicks, 1);
    assert.equal(script.split('quietImage, quietName, depth, responseProvider }, dryRun);').length - 1, 2);
    assert.ok(script.includes("if (responseProvider) throw new Error('Request-local replay auto-swipe is unsupported')"));
});

test('core refuses group, quiet, dry-run and busy provider calls before generation side effects', async () => {
    const state = { selected_group: null, main_api: 'openai', oai_settings: { chat_completion_source: 'custom' },
        chat_completion_sources: { CUSTOM: 'custom' }, isGenerating: () => false };
    const make = () => new Function(...Object.keys(state), generateSource + '\nreturn Generate;')(...Object.values(state));
    const options = { responseProvider: async () => jsonResponse() };
    state.selected_group = 'synthetic-group'; await assert.rejects(make()('normal', options), /does not support/);
    state.selected_group = null; await assert.rejects(make()('quiet', options), /does not support/);
    await assert.rejects(make()('normal', options, true), /does not support/);
    state.isGenerating = () => true; await assert.rejects(make()('regenerate', options), /already running/);
});

test('controller pins result ID, refuses busy, and releases listeners without aborting other work', async () => {
    const context = syntheticContext();
    const gatewayCalls = []; let generated = 0;
    context.generate = async (_type, { responseProvider }) => {
        generated++;
        const response = await responseProvider({ request, depth: 0 });
        return (await response.json()).choices[0].message.content;
    };
    let serial = 0;
    const controller = createReplayController({ getContext: () => context, uuid: () => 'synthetic-id-' + ++serial,
        fetchImpl: async (url, init) => { gatewayCalls.push(JSON.parse(init.body)); return gatewayResponse(url); } });
    context.isGenerating = () => true;
    await assert.rejects(controller.run({ apiKey: 'synthetic-key', resultId: 'synthetic-picked' }), /REPLAY_BUSY/);
    assert.equal(generated, 0);
    context.isGenerating = () => false;
    await controller.run({ apiKey: 'synthetic-key', resultId: 'synthetic-picked', model: 'synthetic-model', replayable: true });
    assert.equal(gatewayCalls[0].resultId, 'synthetic-picked');
    assert.equal(gatewayCalls[0].operationId, 'synthetic-id-2');
    assert.equal(gatewayCalls[0].scope.turnId, 'synthetic-id-1');
    assert.equal(context.eventSource.size('synthetic-chat-changed'), 1);
    controller.dispose(); assert.equal(context.eventSource.size('synthetic-chat-changed'), 0);
    assert.equal(controller.busy, false);
});

test('missing core patch, unsupported source and non-local URLs fail without generation or fetch', async () => {
    const context = syntheticContext(); let generated = 0; let calls = 0;
    context.generate = async () => { generated++; }; delete context.responseProviderCapabilities;
    const controller = createReplayController({ getContext: () => context, fetchImpl: async () => { calls++; return jsonResponse(); } });
    await assert.rejects(controller.run({ apiKey: 'synthetic-key', resultId: 'synthetic-picked' }), /REPLAY_CORE_PATCH_REQUIRED/);
    context.responseProviderCapabilities = { version: 1 }; context.mainApi = 'kobold';
    assert.throws(() => assertCapabilities(context), /REPLAY_CUSTOM_OPENAI_REQUIRED/);
    for (const url of ['https://example.invalid', 'http://127.0.0.1:2333/v1', 'http://user:password@localhost:2333']) {
        assert.throws(() => checkedBaseUrl(url), /REPLAY_INVALID_LOCAL_URL/);
    }
    assert.equal(generated, 0); assert.equal(calls, 0); controller.dispose();
});

test('result list carries only explicit bearer request and requires server result IDs', async () => {
    const calls = [];
    const results = await fetchResults({ apiKey: 'synthetic-key', fetchImpl: async (url, init) => {
        calls.push({ url, init }); return new Response(JSON.stringify([
            { id: 'synthetic-picked', model: 'synthetic-model', replayable: true },
            { id: 'synthetic-not-replayable', model: 'synthetic-model', replayable: false },
        ]));
    } });
    assert.equal(results.length, 1); assert.equal(results[0].resultId, 'synthetic-picked');
    assert.equal(calls[0].url, 'http://127.0.0.1:2333/__ggw/results');
    assert.equal(calls[0].init.headers.Authorization, 'Bearer synthetic-key'); assert.equal(calls[0].init.credentials, 'omit');
    await assert.rejects(fetchResults({ apiKey: 'synthetic-key', fetchImpl: async () => new Response('{"results":[{}]}') }), /FORMAT_MISMATCH/);
});

test('unavailable native YAML and unsupported prompt transforms reject before generation or fetch', async () => {
    const context = syntheticContext(); let generated = 0; let calls = 0;
    context.generate = async () => { generated++; };
    for (const name of ['custom_include_body', 'custom_exclude_body', 'custom_prompt_post_processing']) {
        const expected = name === 'custom_prompt_post_processing' ? /CUSTOM_PARAMETERS_UNSUPPORTED/ : /YAML_UNAVAILABLE/;
        assert.throws(() => normalizeCustomRequest({ ...request, [name]: 'synthetic-nonempty-transform' }), expected);
        context.chatCompletionSettings[name] = 'synthetic-nonempty-transform';
        const controller = createReplayController({ getContext: () => context, fetchImpl: async () => { calls++; return jsonResponse(); } });
        await assert.rejects(controller.run({ apiKey: 'synthetic-key', resultId: 'synthetic-picked', model: 'synthetic-model', replayable: true }), expected);
        controller.dispose(); delete context.chatCompletionSettings[name];
    }
    assert.equal(generated, 0); assert.equal(calls, 0);
});

test('actual default is empty and explicit none remains a supported no-op at both gates', () => {
    assert.match(openai, /custom_prompt_post_processing_types = \{\s+NONE: '',/);
    assert.match(openai, /custom_prompt_post_processing: custom_prompt_post_processing_types.NONE/);
    const context = syntheticContext();
    const baseline = normalizeCustomRequest(request);
    assert.deepEqual(normalizeCustomRequest({ ...request, custom_include_body: '  \n', custom_exclude_body: '\n  ' }), baseline);
    for (const value of [undefined, '', 'none', ' NONE ']) {
        context.chatCompletionSettings.custom_prompt_post_processing = value;
        assert.doesNotThrow(() => assertCapabilities(context));
        assert.deepEqual(normalizeCustomRequest({ ...request, custom_prompt_post_processing: value }), baseline);
    }
    assert.throws(() => normalizeCustomRequest({ ...request, custom_prompt_post_processing: 'merge' }), /CUSTOM_PARAMETERS_UNSUPPORTED/);
});

test('native browser YAML merge and exclude match the actual installed server util functions and precedence', () => {
    const util = readFileSync(checkoutPath(checkout, 'src/util.js'), 'utf8').replaceAll('\r\n', '\n');
    const mergeSource = extract(util, 'export function mergeObjectWithYaml(', '\n/**\n * Removes keys from the object');
    const excludeSource = extract(util, 'export function excludeKeysByYaml(', '\n/**\n * Removes trailing slash');
    const actualMerge = new Function('yaml', mergeSource + '\nreturn mergeObjectWithYaml;')(installedYaml);
    const actualExclude = new Function('yaml', excludeSource + '\nreturn excludeKeysByYaml;')(installedYaml);
    const referenceBody = input => {
        const extra = { logprobs: input.logprobs, top_logprobs: undefined };
        if (extra.logprobs > 0) { extra.top_logprobs = extra.logprobs; extra.logprobs = true; }
        actualMerge(extra, input.custom_include_body);
        if (input.json_schema) extra.response_format = { type: 'json_schema', json_schema: {
            name: input.json_schema.name, strict: input.json_schema.strict ?? true, schema: input.json_schema.value,
        } };
        if (Array.isArray(input.stop) && input.stop.length) extra.stop = input.stop;
        if (Array.isArray(input.tools) && input.tools.length) { extra.tools = input.tools; extra.tool_choice = input.tool_choice; }
        const names = ['messages', 'model', 'temperature', 'max_tokens', 'max_completion_tokens', 'stream',
            'presence_penalty', 'frequency_penalty', 'top_p', 'top_k', 'stop', 'logit_bias', 'seed', 'n'];
        const body = { ...Object.fromEntries(names.map(name => [name, input[name]])), ...extra };
        actualExclude(body, input.custom_exclude_body);
        return JSON.parse(JSON.stringify(body));
    };
    const fixtures = [
        { custom_include_body: 'temperature: 0.7\nsynthetic: { first: one }\nlogprobs: false' },
        { custom_include_body: '- {temperature: 0.2, synthetic: {first: one}}\n- {temperature: 0.9, synthetic: {second: two}}' },
        { custom_include_body: '42', custom_exclude_body: 'null' },
        { custom_include_body: 'broken: [', custom_exclude_body: '[broken' },
        { custom_include_body: '# empty', custom_exclude_body: '[temperature, logit_bias]' },
        { custom_include_body: 'top_p: 0.5', custom_exclude_body: '{top_p: true, seed: false}' },
        { custom_exclude_body: 'seed' },
        { custom_include_body: 'tools: [{synthetic: yaml}]\ntool_choice: required\nstop: [yaml]', tools: [{ type: 'function', function: { name: 'synthetic_native' } }], stop: ['native'] },
        { custom_include_body: 'response_format: {type: synthetic_wrong}', json_schema: { name: 'synthetic_schema', value: { type: 'object' } } },
        { custom_include_body: 'temperature: &synthetic 0.3\ntop_p: *synthetic', custom_exclude_body: ['seed', 'n'].join('\n- ').replace(/^/, '- ') },
    ];
    for (const fixture of fixtures) {
        const input = { ...request, temperature: 1, top_p: 1, seed: 7, n: 1, logprobs: 2, ...fixture };
        assert.deepEqual(normalizeCustomRequest(input, browserYaml), referenceBody(input));
    }
});

test('YAML cannot silently change the selected model or streaming response mode', async () => {
    const previous = globalThis.SillyTavern;
    globalThis.SillyTavern = { libs: { yaml: browserYaml } };
    try {
        const context = syntheticContext(); let calls = 0;
        const provider = createReplayProvider(providerOptions(context, async url => { calls++; return gatewayResponse(url); }));
        await assert.rejects(provider({ request: { ...request, custom_include_body: 'model: synthetic-other-model' } }), /MODEL_MISMATCH/);
        await assert.rejects(provider({ request: { ...request, custom_include_body: 'stream: true' } }), /REQUEST_MISMATCH/);
        assert.equal(calls, 0); provider.close();
    } finally { if (previous === undefined) delete globalThis.SillyTavern; else globalThis.SillyTavern = previous; }
});

test('custom JSON schema projection matches the pinned actual ST flattenSchema helper', () => {
    const util = readFileSync(checkoutPath(checkout, 'src/util.js'), 'utf8').replaceAll('\r\n', '\n');
    const flattenSource = extract(util, 'export function flattenSchema(', '\n/**\n * Writes to a file');
    const actualFlatten = new Function('CHAT_COMPLETION_SOURCES', flattenSource + '\nreturn flattenSchema;')({ VERTEXAI: 'vertexai', MAKERSUITE: 'makersuite' });
    const schema = { $schema: 'synthetic-schema-id', $defs: { Synthetic: { type: 'string' } },
        type: 'object', properties: { marker: { $ref: '#/$defs/Synthetic' } } };
    const body = normalizeCustomRequest({ ...request, json_schema: { name: 'synthetic_schema', value: schema }, logprobs: 3,
        custom_url: 'http://127.0.0.1:2333/v1', include_reasoning: true, reasoning_effort: 'high' });
    assert.deepEqual(body.response_format.json_schema.schema, actualFlatten(schema, 'custom'));
    assert.equal(body.response_format.json_schema.strict, true); assert.equal(body.logprobs, true); assert.equal(body.top_logprobs, 3);
    for (const name of ['type', 'custom_url', 'chat_completion_source', 'include_reasoning', 'reasoning_effort']) assert.equal(body[name], undefined);
});
