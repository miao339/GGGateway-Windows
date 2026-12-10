# GGGateway Windows 2333

这是基于 GGGateway 的 Windows 本地回放预览版。可以在浏览器查看已有记录的正文、原生思考、工具和原始 JSON，并把兼容的完整记录回放给本机的 OpenAI 兼容客户端。**这个版本无法向 Google 发起新的模型生成。** 全新安装的记录列表为空，启动和查看管理页均无需 Google 账号。

## 在 Windows 上启动

1. 在 [Releases](https://github.com/miao339/GGGateway-Windows/releases) 下载名称以 `windows-x64.zip` 结尾的便携包。GitHub 的 `Source code` 压缩包供开发者使用。
2. 把整个 ZIP 解压到一个有写入权限的文件夹。包内附带 Windows x64 Java 运行时。
3. 双击 `Start.bat`，管理页会在默认浏览器打开，也可以访问 <http://127.0.0.1:2333/>。如需自行打开浏览器，可运行 `Start.bat --no-browser`。
4. 在启动窗口按 Ctrl+C 可停止服务。管理页和 API 共用 2333 端口，启动第二份前请先关闭第一份。

## 在酒馆中回放

在 SillyTavern 的聊天补全设置选择自定义 OpenAI 兼容接口，将地址设为 `http://127.0.0.1:2333/v1`，填入管理页「连接酒馆」显示的本地 API Key。酒馆可以使用自己的端口。

打开管理页的「生成记录」，选择一条兼容的完整记录，点击「回放」，然后在客户端提交匹配的模型请求。回放会使用该记录。记录详情可以单独复制或保存正文、原生思考、工具与原始响应。字段是否有内容取决于原始记录。没有选中可用记录时，新生成不可用。可选的酒馆集成及适用版本见 [集成说明](https://github.com/miao339/GGGateway-Windows/blob/v0.1.0-preview.1/integrations/sillytavern-replay/README.md)。

## 数据和网络

程序在解压目录内的 `data/` 子目录保存当前副本的设置和记录。搬迁自己的实例时请先停止服务，再一起移动程序和数据。请勿把 `data/`、Cookie、本地 API Key 或个人聊天记录发到公开仓库或问题单。账号管理可选，使用自己的 Cookie 刷新账号和模型信息时会联系 Google。导入账号不会开启新模型生成。

最近 100 条生成记录按数量保留，排到第 101 条及以后开始计算 24 小时。回到最近 100 条会取消倒计时。手动清空后列表立即隐藏记录。生成记录和上游诊断共用 50 MB（50,000,000 字节）的上限，空间不足时可能更早清理。本机管理页按每页 10 条显示。

## 从源码构建

需要 JDK 21、Gradle 8.13 和 Node.js 22 或更高版本。在仓库根目录运行：

```powershell
gradle --no-daemon clean test installDist
$tests = Get-ChildItem windows/src/test/js/*.test.mjs
node --test $tests.FullName
```

便携包从这个标签的源码和经过 SHA-256 校验的官方 Eclipse Temurin JRE 构建。发版流程会在 Windows 上解压成品，验证独立启动、初始数据和本地 API，再上传 ZIP、校验文件和运行时对应源码。使用者无需安装构建工具。详见 [发布流程](https://github.com/miao339/GGGateway-Windows/blob/v0.1.0-preview.1/.github/workflows/release.yml) 和 [第三方许可](licenses/THIRD-PARTY.md)。

## 项目来源与许可

本项目是独立的 Windows 移植和修改版。原项目是 [GoldenglowMeow/GGGateway](https://github.com/GoldenglowMeow/GGGateway)。网关和本仓库的修改遵循 GNU Affero General Public License 第 3 版。完整条款见 [LICENSE](LICENSE)，来源、修改说明和对应源码地址见 [NOTICE.md](NOTICE.md)。
