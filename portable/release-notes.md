Windows x64 完整功能版，**解压即用**。下载 `GGGateway-2333-windows-x64.zip`，完整解压后双击 `Start.bat`。

**怎么用**

双击后会弹出两个东西：一个黑色命令行窗口，和你默认浏览器里的管理页（<http://127.0.0.1:2333/>）。

- **那个黑窗口就是服务本体，保持它开着就能一直用。** 关掉它服务就停了。
- 不小心关掉网页标签页？没关系——把 `http://127.0.0.1:2333/` 粘到浏览器地址栏就能重新打开。
- 再次双击 `Start.bat` 不会启动第二份，只会帮你把网页重新打开。
- 要停止：关掉黑窗口，或按 Ctrl+C。

**开箱即用**：包内已带 Java 运行时和签名组件 `bin\waa-signer.exe`，不需要另外安装或下载任何东西，导入账号 Cookie 后即可发起 Gemini 生成。

**功能**：流式输出、原生思考、工具调用、多账号调度与限速轮换、生成记录归档与回放。新安装不含任何账号、Cookie 或历史记录。

**网络**：默认 `auto` 模式——检测到系统代理（Clash / v2rayN 打开「系统代理」时）就用它，没有就直连（**开 TUN 的用户走这条，开箱即用**）。也可在 `data/preferences.json` 里把 `proxyMode` 改为 `direct`（强制直连）或 `manual`（只用 `proxyUrl` 里填的地址）。

[完整使用说明](https://github.com/miao339/GGGateway-Windows/blob/v0.3.0/README.md) · [对应源码与许可](https://github.com/miao339/GGGateway-Windows/tree/v0.3.0) · [上游原项目](https://github.com/GoldenglowMeow/GGGateway)
