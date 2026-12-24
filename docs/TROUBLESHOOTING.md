# 常见问题排查（给维护者用）

## 从旧版升级时常见的问题

- **双击后出现 `Use --check or --serve`**。v0.3.1 和 v0.3.2 的启动器会传入旧程序无法识别的参数。请下载 [最新 Windows 便携包](https://github.com/miao339/GGGateway-Windows/releases/latest)，完整解压到新目录。包内已含 Java。
- **移动目录后出现 `Unable to start owned signer` 或 `Owned signer is unavailable or closed`**。请使用 v0.4.1 或更新版本，确认新目录内有 `bin/waa-signer.exe` 且数据目录可写。修复后关闭网关窗口再启动。旧版可能仍在找原目录的程序，单独刷新账号不会重建启动失败的组件。
- **出现 `Go signer rejected proof.mint`**。签名组件已经响应，但拒绝了这次请求。先检查网络和账号状态，查看管理页「上游诊断」，再按需点「刷新账号」。单凭这条消息无法确定 Cookie 已失效。
- **套餐显示不符或反复提示重新登录**。核对导入的 Google 账号和账号序号，点「刷新账号」，查看「套餐查询」和「Cookie 轮换」状态。会话检查和 Cookie 轮换是两件事，缺少可轮换的登录材料时会跳过后者。请勿公开 Cookie、密钥、原始响应或个人聊天记录。
- **模型列表仍是旧的**。打开「选择模型」，点「从 Google 刷新」，选择需要的模型并保存，然后在酒馆刷新列表。若账号未返回该模型，手动刷新不会授予使用权限。


用户报问题时，按下面的顺序看，多数能在前三步定位。

## 第一步：先要这三样信息

1. **启动窗口的完整内容**（截图或复制文字）。`Start.bat` 窗口里的信息最关键。
2. **`data/` 是否已生成**，以及里面有没有 `preferences.json`。
3. **他们怎么连的网**：Clash 开「系统代理」、还是开 TUN、还是都不用。

这三样能区分掉 80% 的问题：起不来 / 起来了但连不上 / 连上了但生成报错。

---

## 症状一：双击后窗口一闪就没了

窗口会停在错误信息上并 `pause`，所以「闪退」通常意味着脚本根本没跑到那里。

- **在压缩包预览里直接双击** → 必然失败。必须完整解压。窗口会提示这一点。
- **解压路径含中文或空格** → Java 21 可能加载不了 DLL/JAR。脚本已内置一次「软链到临时目录」的兜底，若仍失败会明确提示换短路径。
- 让用户在该目录打开 CMD 手动执行 `Start.bat`，看完整报错。

## 症状二：窗口开着，但浏览器打不开页面

按顺序排查：

1. **端口被占**。让用户看窗口里打印的地址，确认是不是 `2333`。若 `data/preferences.json` 里改过 `port`，窗口提示的地址不会跟着变——这是已知限制。
2. **重复双击**。脚本会在端口已监听时走「已在运行」分支，只开网页。若网页仍打不开，说明监听的是别的程序而非本服务。
3. 用 `Get-NetTCPConnection -LocalPort 2333 -State Listen` 看监听进程，再 `Get-CimInstance Win32_Process -Filter "ProcessId=<pid>"` 确认命令行含 `CandidateMainKt`。

## 症状三：能打开管理页，但生成报错

先区分是**本地拦截**还是**上游错误**。管理页「诊断」里会分开显示 Google 原始错误和本地状态码。

| 现象 | 多半是 | 怎么处理 |
|---|---|---|
| 401 / 登录失效 | Cookie 过期 | 重新导入 |
| 403 且提示地区 | IP 被判定地区不支持 | 换节点 |
| 403 但不提地区 | 签名快照老化 | 重启服务（会冷启动重建 Worker） |
| 429 | 该账号该模型限流 | 加账号，或换模型 |
| 503 `google_high_demand` | Google 侧高负载 | 换模型或稍后再试 |
| 提示找不到签名器 | `bin\waa-signer.exe` 被删 | 从 Release 重新取 |

## 症状四：连不上 Google

**这是国内用户最常见的问题**，先确认代理模式。

程序默认 `auto`：

- **Clash / v2rayN 开了「系统代理」** → 读注册表 `HKCU\...\Internet Settings\ProxyEnable`，为 1 时用 `ProxyServer` 里那个地址。
- **开的是 TUN** → 系统代理通常是关的（`ProxyEnable=0`），程序回退直连，由 TUN 在网卡层接管。**这是正常的，不需要额外设置。**
- 两种都不对时，让用户在 `data/preferences.json` 里显式设置：
  - `"proxyMode": "direct"` 强制直连
  - `"proxyMode": "manual"` + `"proxyUrl": "http://127.0.0.1:7897"` 强制走指定代理

注意：签名器有自己的一套探测（环境变量 `AISTUDIO_PROXY` / `HTTPS_PROXY` / `HTTP_PROXY` / `ALL_PROXY`，再探测 7890/7897/10808/10809/2080 端口）。`direct` 模式会清掉这些环境变量，`manual` 模式会把地址显式传给它。

## 症状五：生成到一半断了

- 上游流被中断时会返回 499，这是**客户端主动断开**的语义，不是服务坏了。
- 长输出依赖续写机制（`OutputContinuation`），中途断开会走重连逻辑。
- 若稳定复现，收集该次请求的记录，重点看响应尾部有没有被截断标记。

---

## 快速自检命令

让用户在解压目录执行：

```powershell
# 1. 离线自检（不读配置、不联网）
.\runtime\bin\java.exe -Dgggateway.home=. -cp ".\lib\*" com.gggateway.windows.CandidateMainKt --check

# 2. 签名器自检
.\bin\waa-signer.exe -check
# 期望：{"engine":"spidermonkey-152","mode":"ipc","ok":true}

# 3. 看端口
Get-NetTCPConnection -LocalPort 2333 -State Listen

# 4. 看系统代理设置
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings" /v ProxyEnable
reg query "HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings" /v ProxyServer
```

## 维护时要小心的两件事

1. **`vendor/` 是上游快照，不要手改**。Windows 侧的差异全部收在 `windows/` 下；
   `PlaygroundClient.kt` 和 `LocalGateway.kt` 两个类在 `build.gradle.kts` 里被 exclude，
   由 `windows/.../WindowsPlaygroundClient.kt` 和 `WindowsLocalGateway.kt` 取代。
2. **`LocalGatewayTest` 被整体排除**，因为它断言的是 Android 版 `LocalGateway` 的语义
   （502/503/499 的映射和重试预算分配），而 Windows 覆盖版有意不同。这 7 个用例在开发树里
   同样失败，属于已知基线差异，不是回归。改这块之前先读 `build.gradle.kts` 里的注释。

## 数据与隐私

- 用户数据全在解压目录的 `data/` 下，不写注册表、不写用户目录。
- **绝不能**把 `data/`、Cookie、`preferences.json` 提交到仓库或贴到 issue 里。
- `data/preferences.json` 里含加密的会话材料，报错截图前让用户先确认没带上。
