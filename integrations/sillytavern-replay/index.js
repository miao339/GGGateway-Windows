const MODULE_ID = 'gggateway_exact_replay';
const DEFAULT_BASE_URL = 'http://127.0.0.1:2333';

function fail(code) {
    throw new Error(code);
}

export function checkedBaseUrl(value = DEFAULT_BASE_URL) {
    let url;
    try { url = new URL(value); } catch { fail('REPLAY_INVALID_LOCAL_URL'); }
    if (!['http:', 'https:'].includes(url.protocol) || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)
        || url.username || url.password || url.search || url.hash || !['', '/'].includes(url.pathname)) {
        fail('REPLAY_INVALID_LOCAL_URL');
    }
    return url.origin;
}

function requireCredentials(apiKey) {
    if (typeof apiKey !== 'string' || !apiKey.trim() || /[\r\n]/.test(apiKey)) fail('REPLAY_API_KEY_REQUIRED');
    return apiKey;
}

function noopPromptProcessing(value) { return ['', 'none'].includes(String(value ?? '').trim().toLowerCase()); }
function nativeYaml() { return globalThis.SillyTavern?.libs?.yaml; }
function hasYamlOverrides(value) {
    return ['custom_include_body', 'custom_exclude_body'].some(name => String(value?.[name] ?? '').trim());
}

function parseNativeYaml(value, parser) {
    if (!String(value ?? '').trim()) return undefined;
    if (typeof parser?.parse !== 'function') fail('REPLAY_YAML_UNAVAILABLE');
    try { return parser.parse(value, { logLevel: 'silent' }); } catch { return undefined; }
}

export function assertCapabilities(context) {
    if (context?.responseProviderCapabilities?.version !== 1 || typeof context.generate !== 'function'
        || typeof context.isGenerating !== 'function') fail('REPLAY_CORE_PATCH_REQUIRED');
    if (context.groupId != null && context.groupId !== '') fail('REPLAY_GROUP_UNSUPPORTED');
    if (context.mainApi !== 'openai' || context.chatCompletionSettings?.chat_completion_source !== 'custom') {
        fail('REPLAY_CUSTOM_OPENAI_REQUIRED');
    }
    if (!noopPromptProcessing(context.chatCompletionSettings?.custom_prompt_post_processing)) {
        fail('REPLAY_CUSTOM_PARAMETERS_UNSUPPORTED');
    }
    if (hasYamlOverrides(context.chatCompletionSettings) && typeof nativeYaml()?.parse !== 'function') fail('REPLAY_YAML_UNAVAILABLE');
}

function flattenCustomSchema(input) {
    if (!input || typeof input !== 'object') return input;
    const source = structuredClone(input);
    const definitions = source.$defs || {};
    delete source.$defs;
    const resolve = (value, parents = []) => {
        if (!value || typeof value !== 'object') return value;
        if (Array.isArray(value)) return value.map(item => resolve(item, parents));
        if (typeof value.$ref === 'string' && value.$ref.startsWith('#/$defs/')) {
            const name = value.$ref.split('/').pop();
            return parents.includes(name) || !definitions[name] ? {} : resolve(structuredClone(definitions[name]), [...parents, name]);
        }
        return Object.fromEntries(Object.entries(value).map(([name, item]) => [name, resolve(item, parents)]));
    };
    const result = resolve(source);
    delete result.$schema;
    return result;
}

/** Pinned ST 1.19.1 custom-source projection; unsupported transforms are rejected, never discarded. */
export function normalizeCustomRequest(request, yamlParser = nativeYaml()) {
    if (!noopPromptProcessing(request.custom_prompt_post_processing)) fail('REPLAY_CUSTOM_PARAMETERS_UNSUPPORTED');
    if (!Array.isArray(request.messages) || /^(?:models\/)?(?:gpt-|o[1-9]|koboldcpp\/)/.test(request.model)
        || request.messages.some(message => Array.isArray(message.content)
            && message.content.some(part => part?.type !== 'text'))) fail('REPLAY_CUSTOM_PARAMETERS_UNSUPPORTED');
    const names = ['messages', 'model', 'temperature', 'max_tokens', 'max_completion_tokens', 'stream',
        'presence_penalty', 'frequency_penalty', 'top_p', 'top_k', 'stop', 'logit_bias', 'seed', 'n'];
    const extra = { logprobs: request.logprobs > 0 ? true : request.logprobs, top_logprobs: request.logprobs > 0 ? request.logprobs : undefined };
    const included = parseNativeYaml(request.custom_include_body, yamlParser);
    const pieces = Array.isArray(included) ? included : [included];
    for (const piece of pieces) {
        if (piece && typeof piece === 'object' && !Array.isArray(piece)) {
            if (Object.hasOwn(piece, '__proto__')) fail('REPLAY_CUSTOM_PARAMETERS_UNSUPPORTED');
            Object.assign(extra, piece);
        }
    }
    if (request.json_schema) extra.response_format = { type: 'json_schema', json_schema: {
        name: request.json_schema.name, strict: request.json_schema.strict ?? true, schema: flattenCustomSchema(request.json_schema.value),
    } };
    if (Array.isArray(request.stop) && request.stop.length) extra.stop = request.stop;
    if (Array.isArray(request.tools) && request.tools.length) {
        extra.tools = request.tools;
        extra.tool_choice = request.tool_choice;
    }
    const body = { ...Object.fromEntries(names.map(name => [name, request[name]])), ...extra };
    const excluded = parseNativeYaml(request.custom_exclude_body, yamlParser);
    const keys = Array.isArray(excluded) ? excluded : excluded && typeof excluded === 'object' ? Object.keys(excluded)
        : typeof excluded === 'string' ? [excluded] : [];
    for (const key of keys) delete body[key];
    return JSON.parse(JSON.stringify(body));
}

function identity(context) {
    const chatId = context.getCurrentChatId?.() ?? context.chatId;
    const characterAvatar = context.characters?.[context.characterId]?.avatar;
    if (typeof chatId !== 'string' || !chatId || typeof characterAvatar !== 'string' || !characterAvatar) {
        fail('REPLAY_CHAT_REQUIRED');
    }
    return { chatId, characterAvatar, groupId: context.groupId == null || context.groupId === '' ? '' : String(context.groupId) };
}

function sameScope(context, scope) {
    assertCapabilities(context);
    const current = identity(context);
    if (current.chatId !== scope.chatId || current.characterAvatar !== scope.characterAvatar || current.groupId !== scope.groupId) {
        fail('REPLAY_CONTEXT_CHANGED');
    }
}

function combinedSignal(upstreamSignal, localSignal) {
    const controller = new AbortController();
    const subscriptions = [];
    for (const signal of [upstreamSignal, localSignal]) {
        if (!signal) continue;
        const onAbort = () => controller.abort(new DOMException('Local replay cancelled', 'AbortError'));
        if (signal.aborted) onAbort();
        else {
            signal.addEventListener('abort', onAbort, { once: true });
            subscriptions.push(() => signal.removeEventListener('abort', onAbort));
        }
    }
    return { signal: controller.signal, dispose: () => subscriptions.splice(0).forEach(remove => remove()) };
}

function guardedResponse(response, assertCurrent, connection) {
    if (!response.body) { connection.dispose(); fail('REPLAY_EMPTY_RESPONSE'); }
    const reader = response.body.getReader();
    let done = false;
    const finish = () => { if (!done) { done = true; connection.dispose(); } };
    const body = new ReadableStream({
        async pull(controller) {
            try {
                if (connection.signal.aborted) fail('REPLAY_CANCELLED');
                assertCurrent();
                const chunk = await reader.read();
                if (connection.signal.aborted) fail('REPLAY_CANCELLED');
                assertCurrent();
                if (chunk.done) { finish(); controller.close(); }
                else controller.enqueue(chunk.value);
            } catch (error) {
                finish();
                void reader.cancel().catch(() => {});
                controller.error(error);
            }
        },
        cancel() { finish(); return reader.cancel(); },
    }, { highWaterMark: 0 });
    return new Response(body, { status: response.status, headers: response.headers });
}

/** One immutable result, one click, one response; no global fetch mutation or next-request state. */
export function createReplayProvider({ baseUrl, apiKey, resultId, model, operationId, scope, purpose = 'normal', getContext, fetchImpl = globalThis.fetch }) {
    const base = checkedBaseUrl(baseUrl);
    const key = requireCredentials(apiKey);
    if (![resultId, model, operationId, scope?.turnId].every(value => typeof value === 'string' && value)) fail('REPLAY_ID_REQUIRED');
    if (!['normal', 'regenerate'].includes(purpose)) fail('REPLAY_ENTRY_UNSUPPORTED');
    const pinnedScope = Object.freeze({ ...scope });
    const local = new AbortController();
    let consumed = false;
    let closed = false;
    const assertCurrent = () => {
        if (closed) fail('REPLAY_CANCELLED');
        sameScope(getContext(), pinnedScope);
    };
    const provider = async ({ request, signal, depth = 0 }) => {
        assertCurrent();
        if (!Number.isInteger(depth) || depth < 0) fail('REPLAY_INVALID_DEPTH');
        if (depth > 0 || consumed) fail('REPLAY_EXHAUSTED');
        if (!request || typeof request !== 'object' || typeof request.stream !== 'boolean'
            || request.chat_completion_source !== 'custom' || request.type !== purpose) {
            fail('REPLAY_REQUEST_MISMATCH');
        }
        if (typeof request.model !== 'string' || request.model.replace(/^models\//, '') !== model.replace(/^models\//, '')) {
            fail('REPLAY_MODEL_MISMATCH');
        }
        const effectiveRequest = normalizeCustomRequest(request);
        if (typeof effectiveRequest.model !== 'string' || effectiveRequest.model.replace(/^models\//, '') !== model.replace(/^models\//, '')) {
            fail('REPLAY_MODEL_MISMATCH');
        }
        if (effectiveRequest.stream !== request.stream) fail('REPLAY_REQUEST_MISMATCH');
        if (signal?.aborted) fail('REPLAY_CANCELLED');
        consumed = true;
        const connection = combinedSignal(signal, local.signal);
        try {
            const payload = { resultId, operationId, scope: pinnedScope, purpose,
                request: effectiveRequest };
            const init = {
                method: 'POST', headers: { 'Content-Type': 'application/json', 'Authorization': 'Bearer ' + key },
                signal: connection.signal, credentials: 'omit', cache: 'no-store', redirect: 'error',
            };
            const prepared = await fetchImpl(base + '/__ggw/replay/prepare', { ...init, body: JSON.stringify(payload) });
            assertCurrent();
            if (connection.signal.aborted) fail('REPLAY_CANCELLED');
            if (!prepared.ok) fail('REPLAY_PREPARE_REJECTED_' + prepared.status);
            let ticket;
            try { ticket = (await prepared.json()).ticket; } catch { fail('REPLAY_PREPARE_FORMAT_MISMATCH'); }
            if (typeof ticket !== 'string' || !ticket || ticket.length > 8192) fail('REPLAY_PREPARE_FORMAT_MISMATCH');
            assertCurrent();
            if (connection.signal.aborted) fail('REPLAY_CANCELLED');
            const response = await fetchImpl(base + '/__ggw/replay', { ...init, body: JSON.stringify({ ...payload, ticket }) });
            assertCurrent();
            if (connection.signal.aborted) fail('REPLAY_CANCELLED');
            if (!response.ok) fail('REPLAY_GATEWAY_REJECTED_' + response.status);
            const expected = request.stream ? 'text/event-stream' : 'application/json';
            if (!response.headers.get('content-type')?.toLowerCase().includes(expected)) fail('REPLAY_RESPONSE_FORMAT_MISMATCH');
            return guardedResponse(response, assertCurrent, connection);
        } catch (error) {
            local.abort();
            connection.dispose();
            throw error;
        }
    };
    provider.close = () => { closed = true; local.abort(); };
    return provider;
}

export async function fetchResults({ baseUrl, apiKey, fetchImpl = globalThis.fetch }) {
    const response = await fetchImpl(checkedBaseUrl(baseUrl) + '/__ggw/results', {
        headers: { 'Authorization': 'Bearer ' + requireCredentials(apiKey) },
        credentials: 'omit', cache: 'no-store', redirect: 'error',
    });
    if (!response.ok) fail('REPLAY_RESULTS_REJECTED_' + response.status);
    const data = await response.json();
    if (!Array.isArray(data) || !data.every(item => typeof item?.id === 'string' && item.id
        && typeof item.model === 'string' && item.model) || new Set(data.map(item => item.id)).size !== data.length) {
        fail('REPLAY_RESULTS_FORMAT_MISMATCH');
    }
    return data.filter(item => item.replayable === true).map(item => ({ ...item, resultId: item.id }));
}

export function createReplayController({ getContext, fetchImpl = globalThis.fetch, uuid = () => crypto.randomUUID() }) {
    let active = null;
    let disposed = false;
    const events = getContext().eventSource;
    const changed = getContext().eventTypes?.CHAT_CHANGED;
    const invalidate = () => active?.provider.close();
    if (changed && events?.on) events.on(changed, invalidate);
    return {
        get busy() { return active !== null; },
        async run({ baseUrl, apiKey, resultId, model, replayable, type = 'normal' }) {
            if (disposed) fail('REPLAY_EXTENSION_DISABLED');
            const context = getContext();
            assertCapabilities(context);
            if (!['normal', 'regenerate'].includes(type)) fail('REPLAY_ENTRY_UNSUPPORTED');
            if (active || context.isGenerating()) fail('REPLAY_BUSY');
            if (replayable !== true) fail('REPLAY_RESULT_UNAVAILABLE');
            const scope = Object.freeze({ ...identity(context), turnId: uuid() });
            const operationId = uuid();
            const provider = createReplayProvider({ baseUrl, apiKey, resultId, model, operationId, scope, purpose: type, getContext, fetchImpl });
            const operation = { provider };
            active = operation;
            try { return await context.generate(type, { responseProvider: provider }); }
            finally { provider.close(); if (active === operation) active = null; }
        },
        dispose() {
            disposed = true;
            invalidate();
            if (changed && events?.removeListener) events.removeListener(changed, invalidate);
        },
    };
}

const notices = {
    REPLAY_CORE_PATCH_REQUIRED: '未加载候选核心补丁。取回已禁用，不会发起生成。',
    REPLAY_GROUP_UNSUPPORTED: '候选版暂只支持单聊，请切换到单聊后使用。',
    REPLAY_CUSTOM_OPENAI_REQUIRED: '请使用自定义 OpenAI 聊天补全来源。',
    REPLAY_CHAT_REQUIRED: '请先打开一个角色单聊。',
    REPLAY_BUSY: '当前正在生成，请等它结束后再取回。',
    REPLAY_CONTEXT_CHANGED: '聊天或角色发生变化，本次取回已拒绝。',
    REPLAY_EXHAUSTED: '此结果只有一段；后续工具或续写没有对应缓存，已停止且未请求模型。',
    REPLAY_MODEL_MISMATCH: '当前模型与所选记录不一致，请手动选择匹配模型后再取回。',
    REPLAY_CUSTOM_PARAMETERS_UNSUPPORTED: '这类自定义请求参数尚未完成精确兼容。本次已拒绝，未删除参数或请求模型。',
    REPLAY_YAML_UNAVAILABLE: '酒馆自带的 YAML 解析器不可用，含自定义 body/exclude 的取回已拒绝。',
    REPLAY_RESULT_UNAVAILABLE: '这条结果没有被网关标为可回放，请刷新并重新选择。',
    REPLAY_API_KEY_REQUIRED: '请显式输入并保存候选网关 API Key。',
    REPLAY_INVALID_LOCAL_URL: '请填写本机网关根地址，例如 http://127.0.0.1:2333，不含 /v1。',
};
function notice(error) { return notices[error?.message] ?? '本次取回失败或被取消；未回退到真实模型。'; }

let unmount = null;
export function activate() {
    if (unmount) return;
    const getContext = () => globalThis.SillyTavern.getContext();
    const context = getContext();
    const document = globalThis.document;
    const container = document?.querySelector('#extensions_settings');
    if (!container) return;
    const root = document.createElement('details');
    root.id = MODULE_ID;
    const summary = document.createElement('summary');
    summary.textContent = 'GGGateway 本地精确取回（候选）';
    root.append(summary);
    const add = (tag, text) => {
        const element = document.createElement(tag);
        if (text) element.textContent = text;
        root.append(element);
        return element;
    };
    const saved = context.extensionSettings?.[MODULE_ID] ?? {};
    add('p', '从本地记录选择一个确定结果，交给酒馆本次正常接收流程。候选版仅支持单聊。');
    add('p', '你选择的旧记录会明确绑定到当前单聊；旧记录未自带聊天标识时，不代表已核验它原来属于这个聊天。');
    const baseLabel = add('label', '候选网关根地址 ');
    const base = document.createElement('input');
    base.type = 'url'; base.value = saved.baseUrl ?? DEFAULT_BASE_URL; baseLabel.append(base);
    const keyLabel = add('label', 'API Key ');
    const key = document.createElement('input');
    key.type = 'password'; key.autocomplete = 'off'; key.value = saved.apiKey ?? ''; keyLabel.append(key);
    const save = add('button', '保存这两个连接值'); save.type = 'button';
    const refresh = add('button', '读取本地结果列表'); refresh.type = 'button';
    const selection = add('select');
    const mode = add('select');
    for (const [value, text] of [['normal', '补全当前用户回合'], ['regenerate', '替换最后一个回复']]) {
        const option = document.createElement('option'); option.value = value; option.textContent = text; mode.append(option);
    }
    const replay = add('button', '取回选中的结果'); replay.type = 'button';
    const status = add('p'); status.setAttribute('role', 'status');
    const controller = createReplayController({ getContext });
    const records = new Map();
    const currentSettings = () => getContext().extensionSettings?.[MODULE_ID] ?? { baseUrl: DEFAULT_BASE_URL, apiKey: '' };
    const resetSelection = () => {
        records.clear();
        selection.replaceChildren();
        const option = document.createElement('option'); option.value = ''; option.textContent = '请读取列表并手动选择结果'; selection.append(option);
    };
    resetSelection();
    const check = () => {
        try { assertCapabilities(getContext()); replay.disabled = false; status.textContent = '候选接口已加载；尚未经过真实酒馆验收。'; }
        catch (error) { replay.disabled = true; status.textContent = notice(error); }
    };
    const onSave = () => {
        try {
            const settings = { ...currentSettings(), baseUrl: checkedBaseUrl(base.value), apiKey: requireCredentials(key.value) };
            getContext().extensionSettings[MODULE_ID] = settings;
            getContext().saveSettingsDebounced();
            status.textContent = '已保存显式输入的本地连接值。API Key 以酒馆扩展设置的普通文本方式保存。';
        } catch (error) { status.textContent = notice(error); }
    };
    const onRefresh = async () => {
        refresh.disabled = true;
        try {
            const results = await fetchResults(currentSettings());
            resetSelection();
            for (const result of results) {
                records.set(result.resultId, Object.freeze({ ...result }));
                const option = document.createElement('option'); option.value = result.resultId;
                option.textContent = [result.resultId, result.model, result.status, result.createdAt].filter(value => value != null).join(' · ');
                option.disabled = result.complete === false;
                selection.append(option);
            }
            status.textContent = '已读取 ' + results.length + ' 条元数据；请手动选择一个 resultId。';
        } catch (error) { status.textContent = notice(error); }
        finally { refresh.disabled = false; }
    };
    const onReplay = async () => {
        if (!selection.value) { status.textContent = '请先选择一个明确的 resultId。'; return; }
        replay.disabled = true;
        try {
            const record = records.get(selection.value);
            if (!record) fail('REPLAY_ID_REQUIRED');
            await controller.run({ ...currentSettings(), resultId: record.resultId, model: record.model, replayable: record.replayable, type: mode.value });
            status.textContent = '指定结果已交给酒馆接收；请核对正文、工具处理和保存。';
        } catch (error) { status.textContent = notice(error); }
        finally { replay.disabled = false; }
    };
    save.addEventListener('click', onSave);
    refresh.addEventListener('click', onRefresh);
    replay.addEventListener('click', onReplay);
    context.eventSource?.on(context.eventTypes.CHAT_CHANGED, check);
    container.append(root);
    check();
    unmount = () => {
        controller.dispose();
        context.eventSource?.removeListener(context.eventTypes.CHAT_CHANGED, check);
        save.removeEventListener('click', onSave); refresh.removeEventListener('click', onRefresh); replay.removeEventListener('click', onReplay);
        root.remove();
    };
}
export function disable() { if (unmount) { unmount(); unmount = null; } }
export function clean() { disable(); }
