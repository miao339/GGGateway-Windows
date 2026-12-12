Windows x64 完整功能版，**解压即用**。下载 `GGGateway-2333-windows-x64.zip`，完整解压后双击 `Start.bat`。

**怎么用**

双击后会弹出两个东西：一个黑色命令行窗口，和你默认浏览器里的管理页（<http://127.0.0.1:2333/>）。

- **那个黑窗口就是服务本体，保持它开着就能一直用。** 关掉它服务就停了。
- 不小心关掉网页标签页？没关系——把 `http://127.0.0.1:2333/` 粘到浏览器地址栏就能重新打开。
- 再次双击 `Start.bat` 不会启动第二份，只会帮你把网页重新打开。
- 要停止：关掉黑窗口，或按 Ctrl+C。

包内已带 Java 运行时和签名组件 `bin\waa-signer.exe`，不需要另外安装或下载任何东西。

---

## 本次更新（v0.3.2）

**补齐「五秒断开」的测试覆盖**

功能本身在 v0.3.1 里就有：生成开始后 5 秒内断开算取消，超过 5 秒断开则让生成在后台跑完、结果照常落盘。但这条规则此前没有专门的测试，这次补上 7 条用例，把边界（正好 5 秒、5 秒零 1 毫秒、还没开始生成就断开）都钉死了。

对使用者的实际意义：**点开生成马上关掉页面不会白烧配额；生成中途关掉页面，回来还能在记录里看到完整结果。** 以后维护改动这段逻辑时，不会悄悄弄坏它。

其余功能与 v0.3.1 一致。

---

## 遇到问题

先看 [常见问题排查](https://github.com/miao339/GGGateway-Windows/blob/v0.3.2/docs/TROUBLESHOOTING.md)。

还是没解决就开 [issue](https://github.com/miao339/GGGateway-Windows/issues/new?template=bug_report.md)，模板会提示需要哪些信息。

> **不要在 issue 里贴 `data/` 目录、Cookie、`preferences.json` 或聊天内容。**

[完整使用说明](https://github.com/miao339/GGGateway-Windows/blob/v0.3.2/README.md) · [对应源码与许可](https://github.com/miao339/GGGateway-Windows/tree/v0.3.2) · [上游原项目](https://github.com/GoldenglowMeow/GGGateway)
