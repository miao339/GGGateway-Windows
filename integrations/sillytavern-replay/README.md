# 酒馆精确取回候选接口

此目录包含适用于 SillyTavern 1.19.1 的可选补丁和扩展。测试基线是官方提交 `82b64a45c34facbc98ff4b9f33c067d3ccab6a17`。源文件按 LF 行尾计算的 SHA-256 见 `source-hashes.json`。

## 最小核心改动

`sillytavern-1.19.1-response-provider.patch` 仅涉及三个公开文件：`public/script.js`、`public/scripts/openai.js`、`public/scripts/st-context.js`。

新增接口为 `ctx.generate(type, { responseProvider })`，其中 `responseProvider` 是 `async ({ request, signal, depth }) => Response`。它只替换该调用的那一个传输位置；没有全局 fetch 包装、下一次请求标志、提示词控制标签或全局停止操作。普通插件独立调用不带这个参数时仍走原来的 fetch。

参数随流式与非流式分支、工具递归和自动续写逐层传递。工具解析、消息正则处理、接收事件和保存仍走酒馆原代码。自动续写在候选调用内被等待，避免调用结束后遗失响应提供器。自动 swipe 暂明确拒绝。

入口仅支持单聊 `normal/regenerate`、`mainApi=openai`、来源 `custom`。群聊、quiet、swipe、impersonate、dryRun 或已在生成的入口都会拒绝。`ctx.responseProviderCapabilities.version === 1` 和 `ctx.isGenerating()` 是新增能力探测点。缺少补丁时扩展显示原因，`run` 在调用 Generate 前拒绝。

核心传出的 `request` 是 `JSON.stringify(generate_data)` 原本会发送的完整前端请求体的克隆，含 `type/messages/model/stream/tools/tool_choice/json_schema` 及已有自定义来源字段；它不是已经经 Node 后端归一化的上游请求。扩展会按已核对的 1.19.1 custom source 标准字段投影，把 JSON schema 转为 `response_format` 并按实际 `flattenSchema` 规则展开引用，再把有效 OpenAI body 交给网关。原版输出清理和工具后处理保留。

本轮已补 `custom_include_body/custom_exclude_body`：只复用宿主 `SillyTavern.libs.yaml.parse`，没有增加依赖。来源是公开 `public/lib.js` 的 YAML 导出和 `public/script.js` 的 `SillyTavern.libs`，本机现有包版本为 YAML 2.8.3。合并是浅覆盖；数组中的对象按顺序覆盖，非对象项忽略。随后按本机后端顺序让原生 JSON schema、非空 stop 和工具字段覆盖 YAML，最后执行 exclude；排除支持数组、对象键和单个字符串。畸形 YAML 按原生 util 的规则忽略，解析器警告被静音，防止日志包含输入。解析器不可用且存在非空覆盖时明确拒绝。

已核对 `public/scripts/openai.js:220` 的 `custom_prompt_post_processing_types.NONE` 实际为空串，默认设置在第 506 行使用它。空串、空白和明确的 `none` 均作为不处理；真正的 merge/strict 等提示后处理仍拒绝，没有扩展整个后处理族。多模态内容和需特殊字段处理的 OpenAI/koboldcpp 模型也仍拒绝。`referenceSha256` 保持此前后端、schema 和消息转换的三个参考文件哈希，不重做来源基线。回放不会把提示词发送给真实模型。

合成测试增加了浏览器版本机 YAML 解析器与实际 `src/util.js` 的 `mergeObjectWithYaml/excludeKeysByYaml` 差分，覆盖十组合并、排除及字段优先级输入。YAML 若改变最终模型或令最终 stream 与酒馆解析模式不符，会在 prepare 前拒绝。当前测试总数为 20；仍未进行真实宿主加载或预设验收。

## 扩展到候选网关的合同

默认根地址为 `http://127.0.0.1:2333`。仅接受本机回环根地址，不接受 `/v1` 路径、重定向或远端地址。只在用户点击“保存这两个连接值”后，把地址和非空 API Key 放入 `extensionSettings.gggateway_exact_replay`。这是酒馆扩展设置明文。请求使用 `Authorization: Bearer <api-key>`、`credentials: omit`、`cache: no-store`。

`GET /__ggw/results` 按实际管理接口返回直接数组 `[ { "id": "...", "model": "...", "status": "...", "createdAt": "...", "complete": true, "replayable": true } ]`。`id/model` 必须是非空字符串，结果 ID 不得重复；扩展内部映射 `resultId=id`，仅保留 `replayable===true` 的记录。UI 不读取结果正文，只列元数据，并且不自动选择最新记录。显式 `complete:false` 的条目不可选。

点击时冻结选中的 `resultId` 和记录原样 `model`，并冻结 `scope={chatId,characterAvatar,groupId:'',turnId}`。`turnId` 和 `operationId` 是本次点击新建的独立 UUID；`turnId` 是本次取回回合的关联标识，不冒充酒馆已有持久消息 ID。旧记录没有原始 scope 时，UI 明说这是用户把所选记录明确绑定当前聊天，不声称已验证记录原聊天归属。

获得这次精确 `request` 后按顺序请求：

1. `POST /__ggw/replay/prepare`，体为 `{resultId,operationId,scope,purpose:type,request}`，成功返回非空 `{ticket}`。
2. `POST /__ggw/replay`，体与上一步完全一致并增加 `ticket`，返回由 `request.stream` 决定的 OpenAI SSE 或非流 JSON。

先比较实际 `request.model` 与所选记录 `model`，仅允许忽略 `models/` 前缀。不同即 `REPLAY_MODEL_MISMATCH`，由用户自己选择匹配模型；连接器不覆盖模型、不默默改选。payload 保留实际模型值。工具、工具选择和展开后的 JSON schema 由网关严格检查。不匹配、过期、缺失或 prepare 的 409 都明确失败，不改成真实上游生成。单段候选提供器拒绝所有 `depth>0` 和第二次消费，并报告 `REPLAY_EXHAUSTED`。工具/变量扩展自己发起的独立调用不带本提供器，继续使用原调用流程。

在请求前、prepare 后、交付后及每段响应字节读取时检查当前聊天/角色/群聊与冻结值。聊天变化或扩展关闭只取消本提供器自己发起的本地请求，不调用酒馆全局 stop，也不停止其他插件请求。原生 `normal/regenerate` 的消息操作语义保持，包括 regenerate 会沿原版流程先处理最后一条回复；失败路径是否需要额外的恢复提示仍须真机核对。

## 已执行的离线核对

生成器将输出写到自己的目录。它会先将 CRLF 行尾转换为 LF 再核对源码哈希。内容不匹配会停止。

可复核命令：

```powershell
$env:SILLYTAVERN_ROOT = (Resolve-Path ./SillyTavern).Path
python ./prepare-core-patch.py --source-root $env:SILLYTAVERN_ROOT
node --check ./index.js
node --test ./synthetic-harness.test.mjs
```

`synthetic-harness.test.mjs` 将通过哈希门的公开源码在内存中打补丁，检查三个模块语法，并执行抽出的真实传输、发送包装、自动续写与入口拒绝代码。网关、普通 fetch、上下文和请求全部为合成数据，不调用生产模型或真实服务。完整大函数 Generate 的正常后处理链仍仅有源码证据，没有伪装成浏览器端到端测试。

已对实际目录执行 `git apply --check --whitespace=error` 检查补丁可应用；这不安装、不修改工作树。以后真正应用前必须再次核对 `source-hashes.json` 的三个原始文件哈希，不能仅凭补丁能模糊应用就安装。这里不提供自动安装或绕过哈希的脚本。

## 尚未验收

未安装扩展或核心补丁，未连接候选网关，未运行浏览器或模型生成。扩展管理器加载/禁用/重载、真实 SSE、工具递归后界面状态、原生 regenerate 失败恢复和实际聊天保存仍待受控酒馆验收。跨端口使用还要求候选网关的 CORS 正确允许本机酒馆来源和 Authorization/Content-Type。源文件检查、合成测试、安装、真实运行和用户验收是不同阶段。
