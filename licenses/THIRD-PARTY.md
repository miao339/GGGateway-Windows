# 第三方组件

Windows 便携包内的第三方 JAR 保留原始归档中的版权及许可文件。下列链接指向相应作者或项目。Apache License 2.0、MIT 和随核心补丁使用的 SillyTavern AGPL 条款作为独立文件随本目录分发。

* Kotlin 标准库和反射 2.2.21，兼容模块 jdk7 / jdk8 1.9.10。JetBrains 和贡献者，Apache License 2.0。[Kotlin](https://github.com/JetBrains/kotlin)
* JetBrains Java Annotations 23.0.0。JetBrains 和贡献者，Apache License 2.0。[Java Annotations](https://github.com/JetBrains/java-annotations)
* kotlinx.coroutines 1.10.2、kotlinx.serialization 1.9.0 和 kotlinx-io 0.8.0。JetBrains 和各项目贡献者，Apache License 2.0。[Coroutines](https://github.com/Kotlin/kotlinx.coroutines) · [Serialization](https://github.com/Kotlin/kotlinx.serialization) · [IO](https://github.com/Kotlin/kotlinx-io)
* Ktor 3.3.3。JetBrains 和 Ktor 贡献者，Apache License 2.0。[Ktor](https://github.com/ktorio/ktor)
* Typesafe Config 1.4.5。Lightbend 和项目贡献者，Apache License 2.0。[Config](https://github.com/lightbend/config)
* Jansi 2.4.2。FuseSource 和 Jansi 贡献者，Apache License 2.0。[Jansi](https://github.com/fusesource/jansi)
* OkHttp 4.12.0 和 Okio 3.6.0。Square 和贡献者，Apache License 2.0。OkHttp 的公共后缀数据另保留其归档中的 NOTICE 和 Mozilla Public License 2.0。[OkHttp](https://github.com/square/okhttp) · [Okio](https://github.com/square/okio) · [公共后缀表](https://publicsuffix.org/)
* SLF4J API 2.0.17。QOS.ch 和贡献者，MIT License。[SLF4J](https://www.slf4j.org/)
* WAA Signer（`bin/waa-signer.exe`，可选，**本包已预置**）。源自 [DeconstructedCube/aistudio-api](https://github.com/DeconstructedCube/aistudio-api) 的 `waa-signer/` 目录，其核心抽离自 [Mag1cFall/AIStudio2API](https://github.com/Mag1cFall/AIStudio2API)。两者按 MIT License 分发；AIStudio2API 的完整 MIT 许可与版权声明见本目录 `AIStudio2API-MIT.txt`，来源、署名与校验值见 `WAA-SIGNER.md`。该二进制的对应源码可由上述仓库的 `waa-signer/` 目录获取并自行编译。
* Eclipse Temurin 21.0.13.1+2，Windows x64 HotSpot JRE。OpenJDK、Eclipse Adoptium 及其贡献者。对应二进制保留完整的 `runtime/legal/` 树，包括 GPLv2、Classpath Exception 及组件各自的条款。该运行时独立随包分发。[官方二进制和校验文件](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2) · [此版本对应的 OpenJDK 源码](https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk-sources_21.0.13.1_2.tar.gz) · [Temurin 构建脚本](https://github.com/adoptium/temurin-build)

本项目源码内的上游网关和可选 SillyTavern 补丁请参阅 [来源与修改声明](../NOTICE.md)。
