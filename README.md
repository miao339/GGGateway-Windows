# GGGateway Windows 2333

这是基于 GGGateway 的 Windows 本地网关，把 Google AI Studio 的网页能力转换成本机 OpenAI 兼容接口。导入账号 Cookie 后即可使用 Gemini，支持流式输出、原生思考、工具调用、多账号调度与限速轮换，并可在浏览器查看生成记录的正文、原生思考、工具和原始 JSON。

全新安装不含任何账号、Cookie 或历史记录，启动和查看管理页均无需 Google 账号。

## v0.4.3 更新

- **中断后可以找回更多内容。** 生成中途报错或手动停止后，只要成功保存了可校验的正文或原生思考，就可以尝试「部分回放」。管理页可勾选要回放的内容，悬浮窗默认一起回放。回放不会补写结尾，也不会执行残缺的工具调用。
- **酒馆悬浮窗升级到 1.8.0。** 生成时可以同时看到速度和已生成的 Token 数，展开后可看最近记录的总用量。管理页能区分原生思考文本、只有思考用量和没有返回思考信息。
- **模型余额计入失败和取消。** 明确未登录或会话失效的请求除外。缺少上游用量时按本地可用输入估算，无法估算会标明。数值只供参考，不会改变实际配额。
- **账号可单独重置冷却。** 只清除本机的等待状态，不会增加 Google 配额。生成记录和上游诊断的共用空间提高到 200 MB。
- **按需使用搜索和评分。** 显式声明搜索工具时才启用搜索。独立的 Gemini Decisions 评分接口需要调用方提供自己的 Google 项目密钥。使用前请确认项目的权限和计费状态，评分会把待评分内容与题目发送给 Google。从酒馆网页调用前，先在「酒馆悬浮窗」允许该端口。普通聊天无需配置评分。

已装悬浮窗的用户，请同步更新压缩包内的 `gggateway-monitor` 文件夹并在酒馆按 Ctrl + F5。未使用悬浮窗的用户直接更新网关即可。

### 启用酒馆悬浮窗（可选）

1. 把便携包里的 `gggateway-monitor` 文件夹复制到酒馆的 `public/scripts/extensions/third-party/` 目录。复制后，`index.js` 和 `manifest.json` 应直接位于 `gggateway-monitor` 内。
2. 在 2333 管理页展开「酒馆悬浮窗」，填写酒馆网页地址的端口并点「允许此端口」。例如酒馆地址是 `http://127.0.0.1:8000/`，就填 `8000`。
3. 在酒馆按一次 Ctrl + F5。仅支持同一台电脑上的 HTTP 回环地址。该端口的网页可以查看生成状态、停止任务和安排回放，请只允许可信的本机酒馆端口。随时可以点「关闭访问」。

悬浮窗默认关闭，普通 API 使用无需安装扩展。缓存显示「未报告」表示没有可用的缓存计数。缺少轮换资料时，检查会在本机跳过，和账号是否失效分开显示。

## v0.4.1 更新

修复升级或移动文件夹后仍调用旧版签名组件的问题。新版会使用当前目录随包提供的 `bin/waa-signer.exe`，保留账号、模型选择和连接设置。签名组件启动失败和请求被拒绝会分别显示中文提示。

## v0.4.0 更新

- **模型跟随账号更新。** 网关每 30 分钟自动同步一次。也可以打开「选择模型」，点「从 Google 刷新」。某个账号刷新失败或返回空目录时，会保留它上次成功的结果。
- **新增 Helium 支持。** 内置备用列表移除了 Argon。实际可用模型以各账号返回的目录为准。保存全选后，新模型会自动加入。只勾选部分模型时，网关会保留你的选择。
- **额度按可用账号估算。** 更新了 Helium 和 Ultra 账号的 Neon 额度。每日按北京时间 16 点重置，次数和 Token 任一用尽即视为该账号的对应模型额度耗尽。估算依据是网关本地记录，其他客户端的用量可能造成偏差。
- **生成记录更易查看。** 管理页使用系统字体，生成速度下方显示耗时。在「已生成」旁可勾选一个或多个模型，点「全选」恢复全部记录。

## 在 Windows 上启动

1. 在 [Releases](https://github.com/miao339/GGGateway-Windows/releases) 下载名称以 `windows-x64.zip` 结尾的便携包。GitHub 的 `Source code` 压缩包供开发者使用。
2. 把整个 ZIP 解压到一个有写入权限的文件夹。包内已附带 Windows x64 Java 运行时和签名组件，**不需要另外安装或下载任何东西**。
3. 双击 `Start.bat`。会弹出两个东西：一个黑色的命令行窗口，和你的默认浏览器里的管理页。
   - **那个黑窗口就是服务本体，请保持它开着。** 关掉它服务就停了。
   - 不小心关掉网页标签页也没关系：把 `http://127.0.0.1:2333/` 粘贴到浏览器地址栏就能重新打开。
   - 再次双击 `Start.bat` 不会启动第二份，只会帮你把网页重新打开。
   - 管理页和 API 共用 2333 端口。
4. 停止服务：直接关掉黑窗口，或在窗口里按 Ctrl+C。

### 从旧版升级

先停止旧版，把新版解压到新文件夹。要保留账号、设置和记录，请在首次启动前把旧版的整个 `data` 文件夹复制到新版的 `Start.bat` 旁边。确认新版工作正常后再处理旧目录。本版将路径末尾为 `bin/waa-signer.exe` 的配置视为随包组件。若需使用外部自定义程序，请为它选择其他文件名或子目录。

## 签名组件

压缩包内的 `bin\waa-signer.exe` 是发起 Gemini 生成所需的本地签名组件，已预置，开箱即用。

它按 MIT 许可分发，来自 [DeconstructedCube/aistudio-api](https://github.com/DeconstructedCube/aistudio-api) 的 `waa-signer/`，其核心抽离自 [Mag1cFall/AIStudio2API](https://github.com/Mag1cFall/AIStudio2API)。署名、来源和校验值见 [licenses/WAA-SIGNER.md](licenses/WAA-SIGNER.md)。

- 校验值（SHA-256）：`FD8E11274445ED2BF8572F3C3764D35BF9CCD97898DFE9EF758960DD61C82FAE`
- 它不监听端口，只通过标准输入输出与主程序通信，不含也不上传账号凭据。
- 如果你不想使用预置的二进制，可以删掉它，改用自己的源码编译产物；程序在没有它时仍可启动，只是无法发起新生成。

## 在酒馆中使用

在 SillyTavern 的聊天补全设置选择自定义 OpenAI 兼容接口，将地址设为 `http://127.0.0.1:2333/v1`，填入管理页「连接酒馆」显示的本地 API Key。酒馆可以使用自己的端口。

在管理页展开「导入账号」，通过 Cookie 添加 Google 账号。更改网关的模型选择后，在酒馆中刷新模型列表。打开「生成记录」可以查看历史、回放任意一条完整记录，或单独复制保存正文、原生思考、工具与原始响应。可选的酒馆集成及适用版本见 [集成说明](https://github.com/miao339/GGGateway-Windows/blob/v0.4.3/integrations/sillytavern-replay/README.md)。

## 数据和网络

程序在解压目录内的 `data/` 子目录保存当前副本的设置和记录。搬迁自己的实例时请先停止服务，再一起移动程序和数据。请勿把 `data/`、Cookie、本地 API Key 或个人聊天记录发到公开仓库或问题单。

默认自动检测 Windows 系统代理，未检测到时网关直连。使用 TUN 时通常无需额外配置。详见[网络设置](docs/TROUBLESHOOTING.md)。生成时网关会通过本地 IPC 调用签名组件完成网页侧校验，不额外监听端口。

生成记录和上游诊断共用 200 MB（200,000,000 字节）空间，空间不足时优先清理较旧记录。手动清空会立即隐藏记录，通常在 24 小时后删除，空间不足时可能提前删除。管理页每页显示 10 条记录。

## 从源码构建

需要 JDK 21、Gradle 8.13 和 Node.js 22 或更高版本。在仓库根目录运行：

```powershell
gradle --no-daemon clean test installDist
$tests = Get-ChildItem windows/src/test/js/*.test.mjs
node --test $tests.FullName
```

便携包从这个标签的源码和经过 SHA-256 校验的官方 Eclipse Temurin JRE 构建。发版流程会在 Windows 上解压成品，验证独立启动、初始数据和本地 API，再上传 ZIP、校验文件和运行时对应源码。使用者无需安装构建工具。详见 [发布流程](https://github.com/miao339/GGGateway-Windows/blob/v0.4.3/.github/workflows/release.yml) 和 [第三方许可](licenses/THIRD-PARTY.md)。

## 遇到问题

先看 [常见问题排查](docs/TROUBLESHOOTING.md)，里面覆盖了「窗口一闪就没」「网页打不开」「连不上 Google」「生成报错」等情况的判断和解决办法。

如果还是没解决，请开一个 [issue](https://github.com/miao339/GGGateway-Windows/issues/new?template=bug_report.md)，模板会提示你需要提供哪些信息。

> **不要在 issue 里贴 `data/` 目录、Cookie、`preferences.json` 或聊天内容。** 这些含账号凭据和私人记录。

## 项目来源与许可

本项目是独立的 Windows 移植和修改版。原项目是 [GoldenglowMeow/GGGateway](https://github.com/GoldenglowMeow/GGGateway)。网关和本仓库的修改遵循 GNU Affero General Public License 第 3 版。完整条款见 [LICENSE](LICENSE)，来源、修改说明和对应源码地址见 [NOTICE.md](NOTICE.md)。
