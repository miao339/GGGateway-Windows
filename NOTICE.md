# 来源、许可与修改声明

GGGateway 原项目由 GoldenglowMeow 和 GGGateway 贡献者开发。Windows 版保留原项目所提供的 GNU Affero General Public License 第 3 版全文及已有的版权声明。原始基线见 [GGGateway 源码](https://github.com/GoldenglowMeow/GGGateway/tree/d057b32eb87d740a045237dd8344ddee93be9a20)，随附的原项目许可证位于 [vendor/GGGateway/LICENSE](vendor/GGGateway/LICENSE)。

独立维护者 miao339 于 2026-12-10 整理本 Windows 预览版，修改内容包括 Windows 启动与存储、本地管理界面、OpenAI 兼容连接、记录与回放、测试及 Windows 便携包。2026-12-25 的 v0.4.0 更新了模型目录同步、额度估算、管理页、记录筛选和 Windows 启动流程。同日的 v0.4.1 修复了便携包迁移后的签名组件路径并改进了故障提示。2026-12-26 的 v0.4.2 增加了可选酒馆悬浮窗、单独停止、部分回放和用量显示，改进了账号状态及错误提示。2026-12-29 的 v0.4.3 扩展了中断回放和悬浮窗用量显示，新增手动重置冷却、失败估算、搜索工具兼容与独立评分接口。v0.4.4 增加便携版检查更新、文件校验、备份和回滚功能。此版本由独立维护者发布，与原作者、Google 和 SillyTavern 没有官方隶属或背书关系。上游作者及依赖作者保有其各自的版权。程序按适用许可证提供，不附带担保。

网关及本项目对它的修改按随附的 [GNU AGPL 第 3 版](LICENSE) 发布。本版本的完整对应源码、构建和安装脚本可从 [v0.4.4](https://github.com/miao339/GGGateway-Windows/tree/v0.4.4) 取得。便携包随附的 README.md 和本文件均提供项目链接。修改并向网络用户提供程序时，请遵循许可证第 13 条对对应源码的要求。

可选的 SillyTavern 集成包含基于 SillyTavern 1.19.1 编写的核心补丁。相关上游代码和补丁沿用 GNU AGPL 第 3 版，保留 SillyTavern contributors 的版权。对应基线见 [SillyTavern 源码](https://github.com/SillyTavern/SillyTavern/tree/82b64a45c34facbc98ff4b9f33c067d3ccab6a17)，原始许可见 [licenses/SillyTavern-AGPL-3.0.txt](licenses/SillyTavern-AGPL-3.0.txt)。

随包的 JVM 库及 Eclipse Temurin / OpenJDK 运行时分别使用各自的许可证。版本、原始项目、运行时对应源码及随附许可位置见 [第三方许可](licenses/THIRD-PARTY.md)。
