Windows x64 完整功能版，**解压即用**。下载 `GGGateway-2333-windows-x64.zip`，完整解压后双击 `Start.bat`。

**怎么用**

双击后会弹出两个东西：一个黑色命令行窗口，和你默认浏览器里的管理页（<http://127.0.0.1:2333/>）。

- **那个黑窗口就是服务本体，保持它开着就能一直用。** 关掉它服务就停了。
- 不小心关掉网页标签页？没关系——把 `http://127.0.0.1:2333/` 粘到浏览器地址栏就能重新打开。
- 再次双击 `Start.bat` 不会启动第二份，只会帮你把网页重新打开。
- 要停止：关掉黑窗口，或按 Ctrl+C。

包内已带 Java 运行时和签名组件 `bin\waa-signer.exe`，不需要另外安装或下载任何东西，导入账号 Cookie 后即可发起 Gemini 生成。

---

## 本次更新（v0.3.1）

**管理页全面改版**

界面重新设计了一遍，信息密度和可读性都调整了：记录列表、账号状态、诊断信息的呈现方式都变了样，「重新导入 Cookie 不会解除暂停」这类提示文字也重写了，比之前更说明白。深色/浅色主题下都能看清。

**新增本地余额预览**

生成时可以顺手看到本地余额情况，不用切出去算。

**回放会留下收据**

回放过的记录会留下一条可查的凭据，能确认这次回放用了哪条记录、结果是什么。选中态也改成中性色，不再和「正在生成」混淆。

**断开处理更明确**

上游连接中断时，行为更清楚了：不会再出现「明明失败了却显示成功」的情况。

**记录保留策略调整**

记录的数量与容量规则做了细化，清理逻辑更稳。

**网络**

默认 `auto` 模式——检测到系统代理（Clash / v2rayN 打开「系统代理」时）就用它，没有就直连（**开 TUN 的用户走这条，开箱即用**）。也可在 `data/preferences.json` 里把 `proxyMode` 改为 `direct`（强制直连）或 `manual`（只用 `proxyUrl` 里填的地址）。

**其他**

- 修复了未配置代理时启动即退出的问题。
- 修了若干管理页的竞态问题（快速翻页、清空后立即重载等情况）。

---

## 遇到问题

先看 [常见问题排查](https://github.com/miao339/GGGateway-Windows/blob/v0.3.1/docs/TROUBLESHOOTING.md)，里面覆盖了「窗口一闪就没」「网页打不开」「连不上 Google」「生成报错」等情况的判断和解决办法。

如果还是没解决，请开一个 [issue](https://github.com/miao339/GGGateway-Windows/issues/new?template=bug_report.md)，模板会提示你需要提供哪些信息。

> **不要在 issue 里贴 `data/` 目录、Cookie、`preferences.json` 或聊天内容。**

[完整使用说明](https://github.com/miao339/GGGateway-Windows/blob/v0.3.1/README.md) · [对应源码与许可](https://github.com/miao339/GGGateway-Windows/tree/v0.3.1) · [上游原项目](https://github.com/GoldenglowMeow/GGGateway)
