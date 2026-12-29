// Local SillyTavern extension. No prompt, response, account or key access.
const gateway = 'http://127.0.0.1:2333';
const storageKey = 'gggateway.monitor.v1';
const local = ['127.0.0.1', 'localhost', '[::1]'].includes(location.hostname) && location.protocol === 'http:';
const hostId = 'gggateway-monitor';
if (local && !document.getElementById(hostId)) mount();

function mount() {
    let prefs = {};
    try { prefs = JSON.parse(localStorage.getItem(storageKey) || '{}') || {}; } catch {}
    const save = () => { try { localStorage.setItem(storageKey, JSON.stringify(prefs)); } catch {} };
    const host = document.createElement('div');
    host.id = hostId;
    const root = host.attachShadow({mode: 'open'});
    root.innerHTML = `
    <style>
    :host { all: initial; position: fixed; z-index: 3040; display: block; left: 0; top: 0; color-scheme: dark;
        font: 13px/1.4 system-ui,sans-serif; font-variant-numeric: tabular-nums; color: #f4f7fe;
        --good: #78e4bc; --live: #97bdff; --bad: #ff9895; --dim: #acb7cb; --line: #ffffff18;
        --bg: #131923f7; --shade: 0 8px 32px #05091450, 0 2px 6px #05091433; }
    :host([hidden]), [hidden] { display: none !important; }
    * { box-sizing: border-box; }
    button,a { font: inherit; text-decoration: none; color: inherit; cursor: pointer; }
    button { border: 0; padding: 0; background: none; }
    button:focus-visible,a:focus-visible { outline: 2px solid var(--live); outline-offset: 2px; }
    .shell { background: var(--bg); border: 1px solid #ffffff24; box-shadow: var(--shade); }
    #chip { min-height: 35px; border-radius: 18px; display: flex; gap: 8px; align-items: center;
        padding: 7px 12px; white-space: nowrap; touch-action: none; user-select: none; }
    #chip:hover { border-color: #ffffff55; background: #202938; }
    #chip:active,#fold:active { cursor: grabbing; }
    #chip { background:#131c2bd4; box-shadow:0 3px 10px #05091420; }
    #strips { position:absolute; display:grid; grid-template-columns:minmax(0,1fr); gap:5px; width:min(302px,calc(100vw - 16px));
        overflow:auto; overscroll-behavior:contain; scrollbar-width:thin; border-radius:12px; }
    .stripLine { display:flex; min-width:0; align-items:center; gap:6px; background:#182233a8; border:1px solid #ffffff1c; border-radius:12px; padding-right:6px;
        transition:background .15s ease,border-color .15s ease; }
    .stripLine:hover,.stripLine:focus-within { background:#182233f2; border-color:#ffffff40; }
    .strip { display:grid; grid-template-columns:6px minmax(0,1fr) auto; flex:1; min-width:0; align-items:center;
        gap:2px 7px; padding:6px 3px 6px 10px; border-radius:11px; text-align:left; font-size:12px;
        line-height:16px; white-space:nowrap; --tone:var(--live); }
    .strip[data-phase=waiting],.strip[data-phase=pending],.strip[data-phase=continuing],[data-tone=paused] { --tone:#f4c383; }
    .gap { color:#f4c383; margin-top:3px; font-size:11.5px; }
    .gap:empty { display:none; }
    .strip[data-phase=saving] { --tone:var(--good); }
    .strip[data-phase=thinking],[data-tone=thinking] { --tone:#ceb0ff; }
    .strip:focus-visible { outline-offset:-2px; }
    .strip .dot { grid-area:1/1; box-shadow:0 0 0 3px color-mix(in srgb,var(--tone) 12%,transparent); }
    .strip strong { grid-area:1/2; overflow:hidden; text-overflow:ellipsis; font-weight:600; }
    .control { white-space:normal; overflow-wrap:anywhere; color:#cbd7ed; }
    .stripStats { grid-area:2/1/3/4; min-width:0; display:grid; align-items:baseline; gap:5px;
        grid-template-columns:max-content minmax(0,1fr) max-content; color:var(--tone); font-size:11.5px; }
    .strip time { grid-area:1/3; color:#e0e7f3; text-align:right; font-size:11px; }
    .stripStats small { text-align:center; color:#c9d5e4; font-size:11px; overflow:hidden; text-overflow:ellipsis; }
    .stripStats b { color:#e0e7f3; font-size:11px; font-weight:500; text-align:right; }
    .tokenLine { display:flex; flex-wrap:wrap; justify-content:space-between; gap:1px 6px; font-size:11.5px;
        color:var(--dim); margin-top:3px; }
    .tokenLine span { white-space:nowrap; }
    .tokenLine span:first-child { color:#cbd7ed; }
    .tokenLine:empty { display:none; }
    @media(max-width:309px) {
        .stripStats { grid-template-columns:auto 1fr; row-gap:0; }
        .stripStats small { text-align:right; }
        .stripStats b { grid-column:1/-1; }
    }
    #chip { max-width:calc(100vw - 16px); }
    #summary { overflow:hidden; text-overflow:ellipsis; }
    #chip strong { font-weight: 700; font-size: 12px; letter-spacing: .4px; }
    #summary { padding-left: 8px; border-left: 1px solid #ffffff30; color: var(--tone); font-size: 12px; font-weight: 550; }
    [data-tone=success] { --tone: var(--good); }
    [data-tone=error] { --tone: var(--bad); }
    [data-tone=active] { --tone: var(--live); }
    [data-tone=idle] { --tone: var(--dim); }
    .wave { display: inline-flex; gap: 2px; align-items: center; height: 16px; color: var(--tone); }
    .wave i { width: 2px; border-radius: 2px; background: currentColor; height: 5px; }
    .wave i:nth-child(2) { height: 12px; animation-delay:-.35s!important; }
    .wave i:nth-child(3) { height: 8px; animation-delay:-.6s!important; }
    .wave i:nth-child(4) { height: 15px; animation-delay:-.25s!important; }
    .wave i:nth-child(5) { height: 6px; animation-delay:-.45s!important; }
    @media(prefers-reduced-motion:no-preference) {
        [data-tone=active] .wave i { animation: play .8s ease-in-out infinite alternate; }
        @keyframes play { from {transform:scaleY(.35)} to {transform:scaleY(1)} }
        .stripLine { animation:dropIn .2s ease-out backwards; }
        @keyframes dropIn { from { opacity:0; transform:translateY(-6px); } }
    }
    #panel { width: min(318px,calc(100vw - 16px)); border-radius: 17px; overflow: hidden;
        display:flex; flex-direction:column; max-height: min(610px,calc(100dvh - 16px)); }
    #fold,footer,.line { display:flex; align-items:center; gap: 9px; }
    #fold { width:100%; flex:none; text-align:left; padding: 11px 11px 11px 16px; user-select: none; touch-action: none; border-bottom: 1px solid var(--line); }
    #fold strong { flex:1; font-size: 15px; letter-spacing: .2px; }
    #fold .wave { color: var(--good); }
    #fold:focus-visible { outline-offset:-3px; border-radius:16px 16px 4px 4px; }
    .icon { display:grid; place-items:center; width: 28px; height:28px; border-radius:8px; color:var(--dim); }
    #fold:hover .icon { background: #ffffff17; color: white; }
    #content { padding: 0 15px; overflow:auto; scrollbar-width: thin; overscroll-behavior: contain; }
    h3 { margin: 13px 0 4px; display:flex; align-items:center; gap:6px; color:var(--dim); font-size:12px; font-weight:500; }
    h3 small { font-size:11px; background:#ffffff10; border-radius:5px; padding:0 5px; }
    .row { padding: 9px 0; }
    .row+.row { border-top: 1px solid var(--line); }
    .quick { flex:none; padding:3px 8px; border-radius:7px; color:#bcd5ff; background:#83adff1a; font-size:11.5px; font-weight:550; }
    .quick:hover { background:#83adff33; }
    .quick:disabled { opacity:.55; cursor:default; }
    .quick.stopGeneration { color:#ffb3b1; background:#ff707019; border:1px solid #ff98952e; padding:5px 7px; white-space:nowrap; }
    .quick.stopGeneration:hover:not(:disabled) { background:#ff707039; border-color:#ff989588; }
    .liveLine { display:grid; grid-template-columns:minmax(0,1fr) auto; column-gap:6px; align-items:center; padding:9px 0; }
    .liveLine > .row { display:contents; }
    .liveLine .row > * { grid-column:1; min-width:0; }
    .liveLine .row > :first-child { grid-column:1/-1; }
    .liveLine .stopGeneration { grid-column:2; grid-row:2/5; margin-top:4px; }
    .liveLine + .liveLine { border-top:1px solid var(--line); }
    .liveLine .line.sub { flex-wrap:wrap; gap:1px 5px; }
    .quick.partial,#cancelReplay { color:#ffce91; background:#fbbc651a; }
    #pendingReplay { display:flex; align-items:center; gap:8px; padding:9px 10px; margin-top:10px; border-radius:9px; background:#78e4bc10; color:var(--good); font-size:12px; }
    #pendingText { flex:1; overflow-wrap:anywhere; }
    #actionMessage { font-size:12px; color:#ffce91; margin-top:8px; }
    #actionMessage:empty { display:none; }
    #recent .line.sub { flex-wrap:wrap; gap:3px 6px; }
    #recent .code { margin-left:auto; }
    .line { justify-content:space-between; gap:7px; }
    .name { font-size: 13px; font-weight: 580; overflow: hidden; text-overflow: ellipsis; white-space:nowrap; }
    .phase { color:var(--tone); font-size:12px; font-weight:550; white-space:nowrap; display:flex; align-items:center; gap:5px; }
    .sub { margin-top:3px; color:var(--dim); font-size:11.5px; white-space:nowrap; }
    .code { color:var(--tone); font-size:11px; opacity:.92; }
    .dot { display:inline-block; width:6px; height:6px; border-radius:100%; background: var(--tone); flex:none; }
    #live:not(:empty) { margin: 11px 0 8px; padding: 2px 10px; border-radius: 10px; background: #719ff51a; }
    .tip { padding: 12px 0 16px; color:var(--dim); font-size:12px; line-height:1.65; }
    #error { padding: 14px 0; color: var(--bad); }
    #error+section { opacity: .65; }
    #error[hidden]+section { opacity: 1; }
    footer { justify-content:space-between; padding: 10px 16px; margin-top: 4px; font-size: 12px;
        color:var(--dim); border-top:1px solid var(--line); }
    footer a { color: #c0d4fc; } footer a:hover { text-decoration:underline; }
    #state { display:flex; align-items:center; gap:6px; }
    #stripSwitch { display:inline-flex; align-items:center; gap:6px; font-size:12px; padding:5px 0; }
    #stripSwitch:hover { color:white; }
    #stripSwitch i { width:25px; height:14px; padding:2px; border-radius:9px; background:#505c70; }
    #stripSwitch i::after { content:""; display:block; width:10px; height:10px; border-radius:50%; background:#fff; }
    #stripSwitch[aria-checked=true] i { background:var(--good); }
    #stripSwitch[aria-checked=true] i::after { transform:translateX(11px); background:#123d33; }
    #retry { color: var(--live); margin-left: 8px; text-decoration:underline; }
    </style>
    <button id="chip" class="shell" title="查看生成状态 · 拖动可调整位置" aria-expanded="false" aria-controls="panel">
        <span class="wave" aria-hidden="true"><i></i><i></i><i></i><i></i><i></i></span>
        <strong>GGG</strong><span id="summary">连接中</span>
    </button>
    <div id="strips" role="group" aria-label="正在生成的任务" hidden></div>
    <section id="panel" class="shell" aria-label="GGGateway 生成状态" hidden>
        <button id="fold" type="button" aria-label="收起悬浮窗" title="点击收起 · 拖动调整位置">
            <span class="wave" aria-hidden="true"><i></i><i></i><i></i><i></i><i></i></span>
            <strong>GGGateway</strong>
            <span class="icon">
                <svg width="17" height="17" viewBox="0 0 20 20" aria-hidden="true"><path d="M4 10h12" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>
            </span>
        </button>
        <div id="content">
            <div id="error" class="tip" hidden><span></span><button id="retry">重新连接</button></div>
            <section>
                <div id="live"></div>
                <div id="otherLive" class="sub" hidden></div>
                <div id="pendingReplay" hidden><span id="pendingText"></span><button class="quick" id="cancelReplay" type="button">取消</button></div>
                <div id="actionMessage" role="status"></div>
                <h3><span id="heading">最近生成</span><small id="count">0</small></h3>
                <div id="recent"></div>
            </section>
        </div>
        <footer><span id="state"><i class="dot"></i><span>连接中</span></span>
            <button type="button" id="stripSwitch" role="switch" aria-label="生成磁条" title="收起时，每条正在生成的任务显示一条磁条">生成磁条<i aria-hidden="true"></i></button>
            <a href="http://127.0.0.1:2333/" target="_blank" rel="noreferrer noopener">管理台 ↗</a></footer>
    </section>`;
    const $ = selector => root.querySelector(selector);
    const chip = $('#chip'), panel = $('#panel'), summary = $('#summary');
    const strips = $('#strips'), stripSwitch = $('#stripSwitch');
    let stripSetting;
    const live = $('#live'), recent = $('#recent'), error = $('#error');
    const create = (tag, cls, text) => {
        const el = document.createElement(tag);
        el.className = cls;
        if (text != null) el.textContent = text;
        return el;
    };
    let data = null, failure = '', open = !!prefs.open, drag = null;
    const clamp = n => Math.min(1, Math.max(0,n));
    function place() {
        const x = Number.isFinite(prefs.x) ? clamp(prefs.x) : 1;
        const y = Number.isFinite(prefs.y) ? clamp(prefs.y) : .32;
        const w = host.offsetWidth, h = host.offsetHeight;
        const left = 8 + Math.round(x * Math.max(0, innerWidth - w - 16));
        let top = 8 + Math.round(y * Math.max(0, innerHeight - h - 16));
        host.style.left = left + 'px';
        if (!strips.hidden && !host.hidden) {
            // Keep all strips below the chip, including when dragged to the lower edge.
            const gap = 6, sw = strips.offsetWidth;
            top = Math.max(8, Math.min(top, innerHeight - h - gap - strips.scrollHeight - 8));
            strips.style.left = Math.round(x * (w - sw)) + 'px';
            strips.style.top = (h + gap) + 'px';
            strips.style.maxHeight = Math.max(0, innerHeight - top - h - gap - 8) + 'px';
        }
        host.style.top = top + 'px';
    }
    let switching = false;
    async function toggle(value, focus = true) {
        if (switching) return;
        const motion = value !== open && !host.hidden && host.animate && window.matchMedia('(prefers-reduced-motion:no-preference)').matches;
        if (motion) {
            switching = true;
            host.style.transformOrigin = ((prefs.x ?? 1) * 100) + '% 0%';
            await host.animate([{opacity:1,transform:'none'},{opacity:0,transform:'translateY(-3px) scale(.97)'}],
                {duration:85,easing:'ease-in'}).finished.catch(() => {});
            switching = false;
        }
        open = prefs.open = value;
        chip.hidden = open;
        chip.setAttribute('aria-expanded',String(open));
        panel.hidden = !open;
        render(); save();
        if (motion) host.animate([{opacity:0,transform:'translateY(-6px) scale(.94)'},
            {opacity:1,transform:'translateY(1px) scale(1.008)',offset:.78},{opacity:1,transform:'none'}],
            {duration:190,easing:'ease-out'});
        if (focus) (open ? $('#fold') : chip).focus({preventScroll:true});
    }
    function movable(handle) {
        let suppress = false;
        handle.addEventListener('pointerdown', e => {
            if (!e.isPrimary || e.button !== 0) return;
            suppress = false;
            drag = { id:e.pointerId, x:e.clientX, y:e.clientY, left:host.offsetLeft, top:host.offsetTop };
            handle.setPointerCapture(e.pointerId);
        });
        handle.addEventListener('pointermove', e => {
            if (drag?.id !== e.pointerId) return;
            const dx=e.clientX-drag.x, dy=e.clientY-drag.y;
            if (!suppress && Math.hypot(dx,dy)<5) return;
            suppress = true;
            prefs.x = clamp((drag.left + dx - 8) / Math.max(1,innerWidth-host.offsetWidth-16));
            prefs.y = clamp((drag.top + dy - 8) / Math.max(1,innerHeight-host.offsetHeight-16));
            place();
        });
        handle.addEventListener('lostpointercapture', e => {
            if (drag?.id === e.pointerId) { drag=null; save(); }
        });
        handle.addEventListener('click', e => {
            if (!suppress || e.detail === 0) toggle(handle === chip, e.detail === 0);
            suppress = false;
        });
    }
    movable(chip); movable($('#fold'));
    strips.addEventListener('click', e => {
        if (e.target.closest('.strip')) toggle(true, e.detail === 0);
    });
    function setStrips(enabled) {
        prefs.strips = enabled;
        if (stripSetting) stripSetting.checked = enabled;
        save(); render();
    }
    stripSwitch.addEventListener('click', () => setStrips(prefs.strips === false));
    root.addEventListener('keydown', e => {
        if (e.key === 'Escape' && open) { e.stopPropagation(); toggle(false); }
    });
    const duration = ms => Math.max(0, Math.floor(ms / 1000)) + ' 秒';
    const elapsed = row => Number.isFinite(row.startedAt) ? duration(Date.now() - row.startedAt) : '…';
    function liveMetrics(row, now = Date.now()) {
        const idle = row?.lastGrowth != null ? Math.max(0, now - row.lastGrowth) : 0;
        const stalled = idle >= 10000 && !['saving','stopping'].includes(row.phase);
        const waiting = row?.phase === 'continuing';
        const gap = waiting && Number.isFinite(row.roundStart) ? Math.max(0, now - row.roundStart) : idle;
        const note = waiting ? '等待第 ' + row.round + ' 轮 · ' + Math.floor(gap / 1000) + ' 秒'
            : stalled ? Math.floor(idle / 1000) + ' 秒无 Token 增长' : '';
        const ms = now - row?.averageStart;
        const rate = row?.phase === 'saving' ? row.tokensPerSecond ?? null :
            ms >= 1000 && row?.generatedTokens > 0 ? row.generatedTokens * 1000 / ms : null;
        return { rate, note, stalled };
    }
    const phase = row => row?.phase === 'continuing' ? '等待第' + row.round + '轮' : liveMetrics(row).stalled ? '等待更新' :
        ({waiting:'等待首字',thinking:'思考中',generating:'生成中',saving:'保存中',stopping:'停止中'}[row?.phase] || '请求中');
    const meters = [];
    function refreshMeter({row, badge, rate, gap, item, strip, amount}) {
        const metrics = liveMetrics(row);
        const pause = row.phase === 'continuing' || metrics.stalled;
        const status = phase(row);
        const speedText = metrics.rate === null ? '' : Number(metrics.rate.toFixed(1)) + ' t/s';
        if (strip) {
            const next = row.phase === 'thinking' && thoughtCount(row) ? '已思考 ' + thoughtCount(row) : generated(row);
            if (rate.textContent !== speedText) rate.textContent = speedText;
            if (amount.textContent !== next) amount.textContent = next;
            item.dataset.phase = pause ? 'waiting' : row.phase;
            item.title = [modelTitle(row),status,next,metrics.note, speedText && '平均 ' + speedText,
                Number.isFinite(row.firstOutputMs) && '首字 ' + (row.firstOutputMs/1000).toFixed(1) + ' 秒','点击展开'].filter(Boolean).join(' · ');
        } else {
            item.dataset.tone = pause ? 'paused' : activeTone(row);
            gap.textContent = metrics.note;
            rate.textContent = speedText && '平均 ' + speedText;
            rate.title = '按首次上游成功响应后的总时间计算，含等待';
        }
        if (badge.textContent !== status) badge.textContent = status;
    }
    const thoughtCount = row => row?.thoughtTokens > 0 ? row.thoughtTokens.toLocaleString('zh-CN') + ' Token' : '';
    const known = n => Number.isSafeInteger(n) && n >= 0;
    const tokenText = n => n.toLocaleString('zh-CN') + ' Token';
    // Match the gateway's speed numerator. The live count already includes thought tokens.
    function generated(row) {
        const count = known(row.generatedTokens) ? row.generatedTokens :
            known(row.outputTokens) ? row.outputTokens + (row.thoughtTokens || 0) : null;
        return known(count) ? '已生成 ' + tokenText(count) : '';
    }
    function tokenLine(row, running) {
        const line = create('div','tokenLine');
        const made = generated(row);
        if (made) {
            const el = create('span','',made);
            el.title = '生成量含输出和原生思考' + (thoughtCount(row) ? '，其中思考 ' + thoughtCount(row) : '');
            line.append(el);
        }
        if (running && thoughtCount(row) && (!made || row.generatedTokens !== row.thoughtTokens))
            line.append(create('span','',(made ? '其中思考 ' : '已思考 ') + thoughtCount(row)));
        if (!running && known(row.totalTokens)) {
            const el = create('span','','总计 ' + tokenText(row.totalTokens));
            el.title = '上游报告的本次总用量，包含输入和生成';
            line.append(el);
        }
        return line;
    }
    const activeTone = row => row?.phase === 'thinking' ? 'thinking' : 'active';
    function effortLabel(row) {
        const value = row?.thinkingControl;
        if (!value) return '';
        const levels = {MINIMAL:'Minimal', LOW:'Low', MEDIUM:'Medium', HIGH:'High', XHIGH:'Xhigh',
            DEFAULT:'Default', PENDING:'Pending', UNSENT:'Unsent', UNKNOWN:'Unknown'};
        if (value.startsWith('BUDGET:')) return value === 'BUDGET:-1' ? 'Dynamic' : 'Budget' + value.slice(7);
        return levels[value] || 'Unknown';
    }
    function modelLabel(name, row) {
        const suffix = effortLabel(row);
        return suffix ? name.replace(/-(minimal|low|medium|high|xhigh|default)$/i, '') + '-' + suffix : name;
    }
    function modelTitle(row) {
        return modelLabel(row.model || '未知模型', row) + (row.controlReconstructed ? '（按旧请求推算）' : '');
    }
    const label = row => row.manualStop ? '已停止' : row.waitingReplay ? '等待回放' : row.complete ? '完成' : row.partialReplayable ? '已截断' : row.httpStatus === 499 || ['DISCONNECTED','INTERRUPTED'].includes(row.status)
        ? '已断开' : ({TRUNCATED:'已截断',PARTIAL:'未完成',ARCHIVE_FAILED:'保存失败',ARCHIVE_INVALID:'记录异常'}[row.status] || '失败');
    const model = row => (row.model || '未知模型').replace(/^models\//,'').replace(/^(假流式-)?pg-/, '$1');
    const code = row => row.httpStatus ? 'HTTP ' + row.httpStatus : '';
    const speed = row => row.tokensPerSecond > 0 ? '平均 ' + Number(row.tokensPerSecond.toFixed(1)) + ' t/s' : '';
    function time(row) {
        const date = new Date(row.createdAt);
        if (!Number.isFinite(date.getTime())) return '';
        const today = new Date().toDateString() === date.toDateString();
        return (today ? '' : (date.getMonth()+1) + '/' + date.getDate() + ' ') + date.toLocaleTimeString('zh-CN',{hour12:false});
    }
    let actionBusy = false, actionMessage = '';
    async function replayAction(action, key, row) {
        if (actionBusy || failure || !key) return;
        if (action === 'partial' && !window.confirm(modelLabel(model(row),row) +
            ' 的生成未完整结束。下一次同模型请求会回放已收到的正文和原生思考，可能只有思考，不执行工具。确定继续吗？')) return;
        actionBusy = true; actionMessage = '';
        stop(); render();
        const abort = new AbortController(), timeout = setTimeout(() => abort.abort(), 12000);
        try {
            const response = await fetch(gateway + '/__ggw/tavern-monitor/replay', {
                method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify({action,key}),
                credentials:'omit', cache:'no-store', redirect:'error', referrerPolicy:'no-referrer', signal:abort.signal
            });
            if (!response.ok) throw new Error(String(response.status));
            const result = await response.json();
            if (!result.cursor || !Array.isArray(result.requests) || !Array.isArray(result.recent)) throw new Error('format');
            data = result; failure = '';
        } catch (err) {
            actionMessage = err.message === '409' ? '记录或回放状态已变化，请重新选择。' : '未确认操作结果，请核对管理台。';
        } finally {
            clearTimeout(timeout); actionBusy = false; render(); resume();
        }
    }
    $('#cancelReplay').addEventListener('click', () => replayAction('cancel',data?.pending?.key));
    const pendingStops = new Set();
    async function stopGeneration(key) {
        if (!key || failure || pendingStops.has(key)) return;
        pendingStops.add(key);
        actionMessage = '';
        render();
        const abort = new AbortController(), timeout = setTimeout(() => abort.abort(), 10000);
        try {
            const response = await fetch(gateway + '/__ggw/tavern-monitor/stop', {
                method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify({key}),
                credentials:'omit', cache:'no-store', redirect:'error', referrerPolicy:'no-referrer', signal:abort.signal
            });
            if (!response.ok) throw new Error(String(response.status));
            if (!(await response.json())?.stopping) throw new Error('format');
        } catch (err) {
            pendingStops.delete(key);
            actionMessage = err.message === '409' ? '该请求已经结束或状态已变化。' : '未确认停止，请核对 2333 管理台的生成状态。';
            if (!open) toggle(true,false);
        } finally {
            clearTimeout(timeout);
            render();
        }
    }
    function updateStop(line, row) {
        const key = row?.stopKey;
        let button = line.children[1];
        // Replace the button when the request changes. A pressed button must never switch targets.
        if (button && button.dataset.key !== key) { button.remove(); button = null; }
        if (!key) return;
        if (!button) {
            button = create('button','quick stopGeneration');
            button.type = 'button';
            button.dataset.key = key;
            button.title = '立即断开这条请求的上游连接，其他任务继续';
            button.addEventListener('click', () => stopGeneration(key));
            line.append(button);
        }
        button.disabled = pendingStops.has(key);
        const text = button.disabled ? '停止中' : '停止';
        if (button.textContent !== text) button.textContent = text;
        button.setAttribute('aria-label',text + ' ' + modelTitle(row) + ' ' + time({createdAt:row.startedAt}));
    }
    function makeRow(row, running) {
        const item=create('div','row'), top=create('div','line'), bottom=create('div','line sub');
        item.dataset.tone = running ? activeTone(row) : row.complete ? 'success' : 'error';
        const name = create('span','name',modelLabel(model(row),row)); name.title = modelTitle(row);
        const badge = create('span','phase');
        const status = create('span','',running ? phase(row) : label(row));
        badge.append(create('i','dot'),status);
        top.append(name,badge);
        const info = create('span','');
        if (running) {
            const clock = create('span','',elapsed(row)); clock.dataset.start = row.startedAt;
            info.append('已用 ',clock);
            if (Number.isFinite(row.firstOutputMs)) info.append(' · 首字 ' + (row.firstOutputMs/1000).toFixed(1) + ' 秒');
            const rate = create('span',''), gap = create('div','gap');
            bottom.append(info,rate);
            const meter = {row,badge:status,rate,gap,item};
            meters.push(meter); refreshMeter(meter);
            item.append(top,bottom,gap);
        } else {
            const spent = Number.isFinite(row.durationMs) ? (Math.max(0, row.durationMs) / 1000).toFixed(1) + ' 秒' : '';
            info.textContent = [time(row),spent,speed(row)].filter(Boolean).join(' · ');
            bottom.append(info,create('span','code',code(row)));
            if (row.replayKey) {
                const partial = !!row.partialReplayable;
                const button = create('button',partial ? 'quick partial' : 'quick',partial ? '部分回放' : '回放');
                button.type = 'button'; button.disabled = actionBusy || !!failure;
                button.title = partial ? '下一次同模型请求只回放已保存的正文，结尾可能缺失' : '下一次同模型请求回放这条记录，不请求上游';
                button.setAttribute('aria-label',button.textContent+' '+modelLabel(model(row),row)+' '+time(row));
                button.addEventListener('click', () => replayAction(partial ? 'partial' : 'arm',row.replayKey,row));
                bottom.append(button);
            }
            item.append(top,bottom);
        }
        item.append(tokenLine(row,running));
        return item;
    }
    function renderStrips(running) {
        const enabled = prefs.strips !== false;
        stripSwitch.setAttribute('aria-checked', String(enabled));
        strips.hidden = !enabled || open || !running;
        if (strips.hidden) { strips.replaceChildren(); return; }
        // Reuse buttons so frequent rate changes don't interrupt clicks or keyboard focus.
        while (strips.childElementCount > data.active) strips.lastElementChild.remove();
        for (let i = 0; i < data.active; i++) {
            const row = data.requests[i];
            let line = strips.children[i];
            if (!line) {
                line = create('div','stripLine');
                const item = create('button','strip');
                item.type = 'button';
                const stats = create('div','stripStats');
                stats.append(create('span',''),create('small',''),create('b',''));
                item.append(create('i','dot'),create('strong',''),stats,create('time',''));
                line.append(item);
                strips.append(line);
            }
            updateStop(line,row);
            const item = line.firstElementChild;
            const [,name,stats,clock] = item.children;
            const [state,rate,amount] = stats.children;
            item.dataset.phase = row?.phase || 'pending';
            const full = row ? model(row) : '请求 ' + (i+1);
            const short = full.replace(/^(假流式-)?gemini-(?:4-)?/i, (_,fake) => fake ? '假流式 · ' : '')
                .replace(/(^|· )([a-z])/, (_,prefix,c) => prefix+c.toUpperCase());
            name.textContent = modelLabel(short,row);
            if (row) {
                const meter = {row,badge:state,rate,amount,item,strip:true};
                meters.push(meter); refreshMeter(meter);
            } else {
                state.textContent = '请求中'; rate.textContent = amount.textContent = ''; item.title = full;
            }
            clock.hidden = !Number.isFinite(row?.startedAt);
            if (clock.hidden) { delete clock.dataset.start; clock.textContent = ''; }
            else { clock.dataset.start = row.startedAt; clock.textContent = elapsed(row); }
        }
    }
    function compactStatus() {
        const first = data.requests[0];
        if (data.active === 1) return strips.hidden && first ?
            [modelLabel(model(first),first),phase(first),elapsed(first)].join(' · ') : phase(first);
        if (!strips.hidden) return String(data.active);
        const thinking = data.requests.filter(row => phase(row) === '思考中').length;
        const generating = data.requests.filter(row => phase(row) === '生成中').length;
        const other = data.active - thinking - generating;
        return [thinking && thinking+' 思考中', generating && generating+' 生成中',
            other && other+(thinking || generating ? ' 其他' : ' 条进行中')].filter(Boolean).join(' · ');
    }
    function tick() {
        if (!data?.active || failure) return;
        for (const meter of meters) refreshMeter(meter);
        if (!open) updateChip(data.requests);
        if (!open) {
            const status = compactStatus();
            if (summary.textContent !== status) summary.textContent = status;
        }
        for (const el of (open ? live : strips).querySelectorAll('[data-start]'))
            el.textContent = duration(Date.now()-Number(el.dataset.start));
    }
    let recentKey;
    function updateChip(rows) {
        const single = data.active === 1 ? rows[0] : null;
        chip.dataset.tone = single && (single.phase === 'continuing' || liveMetrics(single).stalled) ?
            'paused' : activeTone(single);
        chip.title = rows.map(row => [modelTitle(row),phase(row),thoughtCount(row),liveMetrics(row).note].filter(Boolean).join(' · ')).join('\n') +
            '\n点击查看生成状态，拖动调整位置';
    }
    function render() {
        const last = data?.recent[0], running = !failure && data?.active > 0;
        for (const key of pendingStops) if (!data?.requests.some(row => row.stopKey === key)) pendingStops.delete(key);
        meters.length = 0;
        renderStrips(running);
        if (!open) {
            chip.dataset.tone = failure ? 'error' : !data ? 'idle' : running ?
                (data.active === 1 ? activeTone(data.requests[0]) : 'active') : last && !last.complete ? 'error' : 'success';
            const status = running ? compactStatus() : failure ? '离线' : !data ? '连接中' : data.pending ? '等待回放' :
                data.replaying ? '回放中' : !last ? '空闲' :
                last.complete ? '已完成' : [label(last), code(last)].filter(Boolean).join(' · ');
            if (summary.textContent !== status) summary.textContent = status;
            if (running) updateChip(data.requests);
            else chip.title = (failure || (last ? [modelTitle(last),code(last)].filter(Boolean).join(' · ') : 'GGGateway')) + '\n点击查看生成状态，拖动调整位置';
            place();
            return;
        }
        $('#state').dataset.tone = failure ? 'error' : data ? 'success' : 'idle';
        $('#state span').textContent = (failure ? '未连接' : data ? '已连接' : '连接中') + ' · 2333';
        error.hidden = !failure;
        $('#error span').textContent = failure;
        $('#heading').textContent = failure && last ? '上次同步' : '最近生成';
        const rows = running ? data.requests : [];
        while (live.childElementCount > rows.length) live.lastElementChild.remove();
        rows.forEach((row,i) => {
            let line = live.children[i];
            if (!line) { line = create('div','liveLine'); live.append(line); }
            const content = makeRow(row,true);
            if (line.firstElementChild) line.firstElementChild.replaceWith(content);
            else line.append(content);
            updateStop(line,row);
        });
        const other = $('#otherLive');
        other.hidden = !running || data.active <= rows.length;
        if (!other.hidden) other.textContent = '另有 '+(data.active-rows.length)+' 条请求处理中';
        const pending = data?.pending;
        $('#pendingReplay').hidden = !pending && !data?.replaying;
        $('#pendingText').textContent = pending ? '等待 ' + model(pending) + (pending.partial ? ' · 部分回放' : ' · 下一次请求回放') :
            data?.replaying ? '正在回放…' : '';
        $('#cancelReplay').hidden = !pending;
        $('#cancelReplay').disabled = actionBusy || !!failure;
        $('#actionMessage').textContent = actionBusy ? '正在更新回放状态…' : actionMessage;
        const key = last ? JSON.stringify([data.recent,actionBusy,!!failure]) : failure || (data ? 'empty' : 'loading');
        if (key !== recentKey) {
            recentKey = key;
            $('#count').textContent = String(data?.recent.length || 0);
            if (last) recent.replaceChildren(...data.recent.map(row => makeRow(row,false)));
            else recent.replaceChildren(create('div','tip',failure?'暂无可显示的记录':data?'还没有生成记录':'正在连接本机网关…'));
        }
        place();
    }

    // One long poll per visible tab. Cursor changes wake the request; no model calls or retries of generations.
    let request, next, clock, retries = 0;
    function stop() {
        clearTimeout(next); clearInterval(clock);
        const old = request; request = null; old?.abort();
    }
    async function watch() {
        if (document.hidden || host.hidden || request || actionBusy || !host.isConnected) return;
        const controller = request = new AbortController();
        const timeout = setTimeout(() => controller.abort(), 24000);
        let delay = 450;
        try {
            const cursor = data && !failure ? '?after='+encodeURIComponent(data.cursor) : '';
            const res = await fetch(gateway+'/__ggw/tavern-monitor'+cursor, {
                credentials:'omit', cache:'no-store', redirect:'error', referrerPolicy:'no-referrer', signal:controller.signal
            });
            if (!res.ok) throw new Error('HTTP ' + res.status);
            const value = await res.json();
            if (!Array.isArray(value.recent) || !Array.isArray(value.requests) || !value.cursor) throw new Error('format');
            if (controller !== request) return;
            if (!data || value.cursor !== data.cursor || failure) {
                data = value; failure = ''; render();
            }
            retries = 0;
        } catch (e) {
            if (controller !== request) return;
            failure = e.message === 'HTTP 429' ? '状态窗口过多，稍后自动重连。' :
                '连接失败，请检查 2333 管理页的「酒馆悬浮窗」是否已允许端口 '+location.port+'。';
            delay = Math.min(30000, 2000 * 2 ** Math.min(retries++,4));
            render();
        } finally {
            clearTimeout(timeout);
            if (controller === request) { request = null; next = setTimeout(watch, delay); }
        }
    }
    function resume() {
        stop();
        if (document.hidden || host.hidden) return;
        clock = setInterval(tick, 1000);
        watch();
    }
    $('#retry').addEventListener('click', () => { retries = 0; resume(); });
    document.body.append(host);
    const settings = document.getElementById('extensions_settings2') || document.getElementById('extensions_settings');
    if (settings) {
        const box = create('div','inline-drawer');
        box.innerHTML = `<div class="inline-drawer-toggle inline-drawer-header"><b>GGGateway · 生成悬浮窗</b>
            <div class="inline-drawer-icon fa-solid fa-circle-chevron-down down"></div></div>
            <div class="inline-drawer-content"><label class="checkbox_label"><input type="checkbox">显示悬浮窗</label>
            <label class="checkbox_label"><input type="checkbox" class="ggg-strips">收起时在胶囊下方显示生成磁条</label>
            <small>本机 2333 · 点击展开最近 5 条生成，拖动胶囊或标题栏调整位置。</small>
            <button type="button" class="menu_button" style="width:auto">重置位置</button></div>`;
        const enabled = box.querySelector('input');
        stripSetting = box.querySelector('.ggg-strips');
        stripSetting.checked = prefs.strips !== false;
        stripSetting.addEventListener('change', () => setStrips(stripSetting.checked));
        enabled.checked = prefs.visible !== false;
        enabled.addEventListener('change', () => {
            prefs.visible = enabled.checked; host.hidden = !prefs.visible;
            save(); place(); resume();
        });
        box.querySelector('button').addEventListener('click', () => {
            delete prefs.x; delete prefs.y;
            prefs.visible = enabled.checked = true; host.hidden = false; toggle(false,false); resume();
        });
        settings.append(box);
    }
    host.hidden = !!settings && prefs.visible === false;
    new ResizeObserver(place).observe(host);
    window.addEventListener('resize',place);
    document.addEventListener('visibilitychange',resume);
    window.addEventListener('pagehide',stop);
    window.addEventListener('pageshow',resume);
    toggle(open,false); resume();
}
