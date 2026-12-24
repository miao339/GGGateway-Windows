## v0.4.0 · 模型自动同步和生成记录筛选

- **模型跟随账号更新。** 网关每 30 分钟自动同步一次。也可以打开「选择模型」，点「从 Google 刷新」。某个账号刷新失败或返回空目录时，会保留它上次成功的结果。
- **新增 Helium 支持。** 内置备用列表移除了 Argon。实际可用模型以各账号返回的目录为准。保存全选后，新模型会自动加入。只勾选部分模型时，网关会保留你的选择。
- **额度按可用账号估算。** 更新了 Helium 和 Ultra 账号的 Neon 额度。每日按北京时间 16 点重置，次数和 Token 任一用尽即视为该账号的对应模型额度耗尽。估算依据是网关本地记录，其他客户端的用量可能造成偏差。
- **生成记录更易查看。** 管理页使用系统字体，生成速度下方显示耗时。在「已生成」旁可勾选一个或多个模型，点「全选」恢复全部记录。
- **修复双击启动。** 修复启动器传入打开浏览器的参数后程序直接退出的问题。系统无法自动打开网页时，可手动访问 <http://127.0.0.1:2333/>。

## 下载与升级

请下载 `GGGateway-2333-windows-x64.zip`，完整解压后双击 `Start.bat`。包内已带 Java 运行时和签名组件。请保持命令行窗口开启，关闭窗口即停止服务。

先停止旧版，把新版解压到新文件夹。要保留账号、设置和记录，请在首次启动前把旧版的整个 `data` 文件夹复制到新版的 `Start.bat` 旁边。确认新版工作正常后再处理旧目录。

酒馆连接地址仍为 `http://127.0.0.1:2333/v1`。升级后如需自动加入新模型，请在「选择模型」中全选并保存，然后回酒馆刷新模型列表。

## 遇到问题

先看 [常见问题排查](https://github.com/miao339/GGGateway-Windows/blob/v0.4.0/docs/TROUBLESHOOTING.md)。

还是没解决就开 [issue](https://github.com/miao339/GGGateway-Windows/issues/new?template=bug_report.md)，模板会提示需要哪些信息。

> **不要在 issue 里贴 `data/` 目录、Cookie、`preferences.json` 或聊天内容。**

[完整使用说明](https://github.com/miao339/GGGateway-Windows/blob/v0.4.0/README.md) · [对应源码与许可](https://github.com/miao339/GGGateway-Windows/tree/v0.4.0) · [上游原项目](https://github.com/GoldenglowMeow/GGGateway)
