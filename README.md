# GGGateway Windows 2333

这是基于 GGGateway 的 Windows 本地网关，把 Google AI Studio 的网页能力转换成本机 OpenAI 兼容接口。功能与本机开发版一致：导入账号 Cookie 后可发起新的 Gemini 模型生成，支持流式输出、原生思考、工具调用、多账号调度与限速轮换，并可在浏览器查看生成记录的正文、原生思考、工具和原始 JSON。

全新安装不含任何账号、Cookie 或历史记录，启动和查看管理页均无需 Google 账号。

## 在 Windows 上启动

1. 在 [Releases](https://github.com/miao339/GGGateway-Windows/releases) 下载名称以 `windows-x64.zip` 结尾的便携包。GitHub 的 `Source code` 压缩包供开发者使用。
2. 把整个 ZIP 解压到一个有写入权限的文件夹。包内已附带 Windows x64 Java 运行时和签名组件，**不需要另外安装或下载任何东西**。
3. 双击 `Start.bat`。会弹出两个东西：一个黑色的命令行窗口，和你的默认浏览器里的管理页。
   - **那个黑窗口就是服务本体，请保持它开着。** 关掉它服务就停了。
   - 不小心关掉网页标签页也没关系：把 `http://127.0.0.1:2333/` 粘贴到浏览器地址栏就能重新打开。
   - 再次双击 `Start.bat` 不会启动第二份，只会帮你把网页重新打开。
   - 管理页和 API 共用 2333 端口。
4. 停止服务：直接关掉黑窗口，或在窗口里按 Ctrl+C。

## 签名组件

压缩包内的 `bin\waa-signer.exe` 是发起 Gemini 生成所需的本地签名组件，已预置，开箱即用。

它按 MIT 许可分发，来自 [DeconstructedCube/aistudio-api](https://github.com/DeconstructedCube/aistudio-api) 的 `waa-signer/`，其核心抽离自 [Mag1cFall/AIStudio2API](https://github.com/Mag1cFall/AIStudio2API)。署名、来源和校验值见 [licenses/WAA-SIGNER.md](licenses/WAA-SIGNER.md)。

- 校验值（SHA-256）：`FD8E11274445ED2BF8572F3C3764D35BF9CCD97898DFE9EF758960DD61C82FAE`
- 它不监听端口，只通过标准输入输出与主程序通信，不含也不上传账号凭据。
- 如果你不想使用预置的二进制，可以删掉它，改用自己的源码编译产物；程序在没有它时仍可启动，只是无法发起新生成。

## 在酒馆中使用

在 SillyTavern 的聊天补全设置选择自定义 OpenAI 兼容接口，将地址设为 `http://127.0.0.1:2333/v1`，填入管理页「连接酒馆」显示的本地 API Key。酒馆可以使用自己的端口。

在管理页「账号」中通过网页登录或导入 Cookie 添加 Google 账号后即可发起生成。打开「生成记录」可以查看历史、回放任意一条完整记录，或单独复制保存正文、原生思考、工具与原始响应。可选的酒馆集成及适用版本见 [集成说明](https://github.com/miao339/GGGateway-Windows/blob/v0.2.0/integrations/sillytavern-replay/README.md)。

## 数据和网络

程序在解压目录内的 `data/` 子目录保存当前副本的设置和记录。搬迁自己的实例时请先停止服务，再一起移动程序和数据。请勿把 `data/`、Cookie、本地 API Key 或个人聊天记录发到公开仓库或问题单。

默认不设置代理，程序直连 Google；如需代理，请在管理页或 `preferences.json` 的 `proxyUrl` 填入自己的地址。生成时网关会通过本地 IPC 调用签名组件完成网页侧校验，不额外监听端口。

最近 100 条生成记录按数量保留，排到第 101 条及以后开始计算 24 小时。回到最近 100 条会取消倒计时。手动清空后列表立即隐藏记录。生成记录和上游诊断共用 50 MB（50,000,000 字节）的上限，空间不足时可能更早清理。本机管理页按每页 10 条显示。

## 从源码构建

需要 JDK 21、Gradle 8.13 和 Node.js 22 或更高版本。在仓库根目录运行：

```powershell
gradle --no-daemon clean test installDist
$tests = Get-ChildItem windows/src/test/js/*.test.mjs
node --test $tests.FullName
```

便携包从这个标签的源码和经过 SHA-256 校验的官方 Eclipse Temurin JRE 构建。发版流程会在 Windows 上解压成品，验证独立启动、初始数据和本地 API，再上传 ZIP、校验文件和运行时对应源码。使用者无需安装构建工具。详见 [发布流程](https://github.com/miao339/GGGateway-Windows/blob/v0.2.0/.github/workflows/release.yml) 和 [第三方许可](licenses/THIRD-PARTY.md)。

## 遇到问题

先看 [常见问题排查](docs/TROUBLESHOOTING.md)，里面覆盖了「窗口一闪就没」「网页打不开」「连不上 Google」「生成报错」等情况的判断和解决办法。

如果还是没解决，请开一个 [issue](https://github.com/miao339/GGGateway-Windows/issues/new?template=bug_report.md)，模板会提示你需要提供哪些信息。

> **不要在 issue 里贴 `data/` 目录、Cookie、`preferences.json` 或聊天内容。** 这些含账号凭据和私人记录。

## 项目来源与许可

本项目是独立的 Windows 移植和修改版。原项目是 [GoldenglowMeow/GGGateway](https://github.com/GoldenglowMeow/GGGateway)。网关和本仓库的修改遵循 GNU Affero General Public License 第 3 版。完整条款见 [LICENSE](LICENSE)，来源、修改说明和对应源码地址见 [NOTICE.md](NOTICE.md)。
