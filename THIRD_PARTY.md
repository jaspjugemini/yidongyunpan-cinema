# 第三方组件

本仓库不附带第三方二进制，`fetch-deps.sh` 在构建时下载：

| 组件 | 用途 | 许可证 |
|---|---|---|
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（含 ONNX Runtime） | AI 字幕本地语音识别原生库（arm64-v8a） | Apache-2.0 |
| [Apache Commons Compress](https://commons.apache.org/proper/commons-compress/) 1.21 | 解压识别模型 tar.bz2 | Apache-2.0 |

源码中 `app/src/com/k2fsa/sherpa/onnx/` 是按 sherpa-onnx 官方
Kotlin API 手写的同名 Java 绑定类，上游为 Apache-2.0。

AI 字幕识别模型（SenseVoiceSmall int8、Silero VAD）在 App 首次使用时
从 sherpa-onnx 的 GitHub Releases 下载，不在本仓库内，
按其上游许可证使用。

移动云盘接口形状参考社区项目 cloud139（MIT）与 OpenList 139 驱动文档，
本项目为独立实现，未复制其代码。
