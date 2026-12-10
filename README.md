# GGGateway Windows 2333

这是基于 GGGateway 的 Windows 本地网关，把 Google AI Studio 的网页能力转换成本机 OpenAI 兼容接口。功能与本机开发版一致：导入账号 Cookie 后可发起新的 Gemini 模型生成，支持流式输出、原生思考、工具调用、多账号调度与限速轮换，并可在浏览器查看生成记录的正文、原生思考、工具和原始 JSON。

全新安装不含任何账号、Cookie 或历史记录，启动和查看管理页均无需 Google 账号。

## 在 Windows 上启动

1. 在 [Releases](https://github.com/miao339/GGGateway-Windows/releases) 下载名称以 `windows-x64.zip` 结尾的便携包。GitHub 的 `Source code` 压缩包供开发者使用。
2. 把整个 ZIP 解压到一个有写入权限的文件夹。包内附带 Windows x64 Java 运行时。
3. 双击 `Start.bat`，管理页会在默认浏览器打开，也可以访问 <http://127.0.0.1:2333/>。如需自行打开浏览器，可运行 `Start.bat --no-browser`。
4. 在启动窗口按 Ctrl+C 可停止服务。管理页和 API 共用 2333 端口，启动第二份前请先关闭第一份。

## 签名组件

发起新的 Google 模型生成需要一个本地签名组件 `waa-signer.exe`。它按 MIT 许可分发，**不随压缩包预置**，请自行下载后放到解压目录的 `bin\` 下：

```
GGGateway-2333\
  bin\
    waa-signer.exe
```

- 来源：[DeconstructedCube/aistudio-api](https://github.com/DeconstructedCube/aistudio-api) 的 `waa-signer/`，对应源码在同一路径下，可自行用 `build.bat` 编译。
- 校验值（SHA-256）：`FD8E11274445ED2BF8572F3C3764D35BF9CCD97898DFE9EF758960DD61C82FAE`
- 没有该文件时程序仍可启动并查看、回放已有记录，但无法发起新生成，启动窗口会给出提示。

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

## 项目来源与许可

本项目是独立的 Windows 移植和修改版。原项目是 [GoldenglowMeow/GGGateway](https://github.com/GoldenglowMeow/GGGateway)。网关和本仓库的修改遵循 GNU Affero General Public License 第 3 版。完整条款见 [LICENSE](LICENSE)，来源、修改说明和对应源码地址见 [NOTICE.md](NOTICE.md)。
