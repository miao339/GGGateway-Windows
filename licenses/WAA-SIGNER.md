# waa-signer.exe 第三方许可说明

本便携包内含 `bin/waa-signer.exe`，它是可选的本地 WAA 签名组件，用于发起新的
Gemini 模型生成。它**不是**本项目（GGGateway Windows）的代码。

## 来源

| 项目 | 地址 | 许可 | 说明 |
|---|---|---|---|
| DeconstructedCube/aistudio-api | <https://github.com/DeconstructedCube/aistudio-api> | MIT（作者在 README 中声明） | `waa-signer/` 目录即本二进制的直接来源 |
| Mag1cFall/AIStudio2API | <https://github.com/Mag1cFall/AIStudio2API> | MIT | `waa-signer` 的核心内核由它抽离而来；其 LICENSE 全文见本目录 `AIStudio2API-MIT.txt` |

## 许可履行说明（如实披露）

`AIStudio2API` 的 MIT 许可全文与版权声明 **已随本包附带**，见
[`AIStudio2API-MIT.txt`](AIStudio2API-MIT.txt)（Copyright (c) 2026 Mag1cFall）。

`DeconstructedCube/aistudio-api` 在其 README 的「开源协议」一节声明本项目基于
**MIT License** 开源，但该仓库根目录下的 `LICENSE` 文件目前缺失（访问返回 404），
因此无法附上该仓库自己的许可原文。本包以如下方式履行 MIT 的署名义务：

- 明确标注二进制来源仓库、路径（`waa-signer/`）与作者；
- 附上其上游核心 `AIStudio2API` 的完整 MIT 许可与版权声明；
- 该二进制的**完整对应源码**可由上述仓库 `waa-signer/` 目录获取，并使用仓库内的
  `build.bat` / `build.ps1` / `build.sh` 自行重新编译。

若你是 `aistudio-api` 的作者并希望调整这里的署名方式，或希望补上仓库的 `LICENSE`
文件，请在本项目开一个 issue，我会立即更正。

## 校验值

```
SHA-256  FD8E11274445ED2BF8572F3C3764D35BF9CCD97898DFE9EF758960DD61C82FAE
```

可用 PowerShell 核对：

```powershell
Get-FileHash .\bin\waa-signer.exe -Algorithm SHA256
```

## 你还需要知道

- 这个组件不监听任何端口，只通过标准输入输出与主程序通信，主程序退出时它也会退出。
- 它不含、也不会上传任何账号凭据；凭据由主程序管理。
- 如果你不信任预置的二进制，可以：删掉 `bin\waa-signer.exe`，改从源码自行编译后放回
  同名位置。功能不受影响。
