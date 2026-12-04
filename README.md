<div align="center">

<img src="desktop/app/src/main/resources/desktop/app.svg" width="96" height="96" alt="黎明界助手图标" />

# 黎明界助手 · Windows 桌面版

面向 Windows 的《公主连结 Re:Dive》黎明界多设备自动化管理与决策助手。  
游戏仅在模拟器内运行，桌面端负责多开隔离调度、本地识别决策与运行数据记录。

[![Latest Release](https://img.shields.io/github/v/release/Flysky701/LimingjieDesktop?include_prereleases&style=flat-square&label=Release&color=6952d5)](https://github.com/Flysky701/LimingjieDesktop/releases)
[![Windows Desktop CI](https://github.com/Flysky701/LimingjieDesktop/actions/workflows/desktop-ci.yml/badge.svg)](https://github.com/Flysky701/LimingjieDesktop/actions/workflows/desktop-ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Windows_10%2F11_x64-0078D6?style=flat-square)](docs/USER-GUIDE.md#安装与启动)
[![License](https://img.shields.io/badge/License-CC_BY--NC--SA_4.0-555555?style=flat-square)](LICENSE)

[下载便携版](https://github.com/Flysky701/LimingjieDesktop/releases/latest) · [所有发布](https://github.com/Flysky701/LimingjieDesktop/releases) · [使用指南](docs/USER-GUIDE.md) · [开发说明](docs/DEVELOPMENT.md) · [已知限制](docs/KNOWN_LIMITATIONS.md) · [配套模型仓 LimingjieNN](https://github.com/Flysky701/LimingjieNN)

</div>

> [!WARNING]
> **非官方工具**：本项目与游戏官方无关，自动操作及非官方接口访问可能触发账号限制或封禁。使用前请先了解[使用风险与许可](docs/USER-GUIDE.md#使用风险与许可)。

## 核心特性

- **多设备并行与进程隔离**：支持多台模拟器同时运行；每台设备拥有独立运行标签与独立后台 Worker JVM，主进程统一托管共享数据，提供 `F5` / `F6` / `F7` 快捷键与一键「停止全部」。
- **本地双塔 ONNX 选队与全局收益规划**：内置由 [黎明界NN（LimingjieNN）](https://github.com/Flysky701/LimingjieNN) 训练的双塔 ONNX 本地战斗选队模型与 Path B 全局收益规划（官方高分路线规划、局内重规划及商店/事件/遗物/选角边际估值）；支持在策略页独立开关、自定义模型目录校验重载，并在禁用或校验失败时自动回退规则评分。
- **多模拟器适配与本地视觉识别**：自动发现 MuMu、雷电与蓝叠模拟器的运行端口并支持手动添加；支持 **1920 × 1080** 与 **1280 × 720**（开放测试）横屏画面识别、MaaTouch / ADB 触控及内置中文 PP-OCRv5 ONNX 识别。
- **账号管理、策略互通与安全护栏**：集中管理多服务器账号与全局策略，通过 Windows DPAPI 加密本机凭据，实施同账号/UID 并发租约互斥以及动作前实时前台与分辨率校验；支持与 Android 端互通的 `LABY1.` 策略分享码、导入差异预览与一键撤销。
- **运行图表与诊断闭环**：提供按设备/账号/策略筛选的通关分数与耗时双轴图表、脱敏日志检索，支持一键导出诊断包（含进程日志、内核事件与事故现场 PNG）及用于离线评测的匿名回放数据（`replays.jsonl`）。

## 运行环境

| 项目 | 要求与说明 |
| --- | --- |
| **操作系统** | Windows 10（1809 或更高版本）/ Windows 11 64 位；便携包自带 Java 21 |
| **内存建议** | 至少 4 GB 可用内存，另为模拟器预留独立运行内存 |
| **模拟器** | MuMu、雷电、蓝叠（Android 8.0 及以上实例），开启本地 ADB 调试 |
| **分辨率与画面** | **1920 × 1080** 或 **1280 × 720**（开放测试）横屏；隐藏 Android 虚拟导航栏，游戏内关闭「播放角色加入动画」 |
| **触控与 ADB** | 默认使用 MaaTouch（迷宫地图拖拽必需），常规点击支持 ADB 回退；自动探测模拟器内置 `adb.exe`，也可手动指定或下载 Platform Tools |

## 快速开始

1. **下载并核对校验值**  
   前往 [Releases](https://github.com/Flysky701/LimingjieDesktop/releases/latest) 下载 Windows 便携 ZIP 与同名 `.sha256` 文件，校验通过后完整解压至可写目录（如 `D:\Tools\LimingjieAssistant`）：

   ```powershell
   Get-FileHash .\LimingjieAssistant-*.zip -Algorithm SHA256
   ```

2. **准备模拟器**  
   将模拟器设为 **1920 × 1080**（或 `1280 × 720`）横屏，隐藏虚拟导航栏，开启本地 ADB 调试，并在游戏「黎明界设置」中关闭「播放角色加入动画」。

3. **连接设备并绑定账号**  
   运行 `LimingjieAssistant.exe`，在「账号」页添加账号，在「设备」页连接已检测到的模拟器并绑定对应账号。

4. **配置策略并启动任务**  
   打开设备运行页，设置公会目标与策略并保存，按 `F5` 开始运行（`F6` 暂停/继续，`F7` 停止）。

<details>
<summary>运行环境自检（可选）</summary>

可在解压目录运行以下命令检查资源、OCR 样图、数据库、凭据加密与网络 TLS 环境（使用独立测试目录，不影响正式数据）：

```powershell
.\LimingjieAssistant.exe --self-test --report report.json --data-dir '.\自检数据'
```

</details>

完整操作说明、快捷键、备份迁移与常见问题排查请参见[使用指南](docs/USER-GUIDE.md)。

## 系统架构

桌面端采用 **主控进程 + 每设备独立 Worker JVM** 的多进程隔离架构，单台模拟器的采集、OCR 与决策异常不会影响其他设备或主数据服务：

```mermaid
flowchart LR
  subgraph Host["Windows 桌面端"]
    subgraph Supervisor["主进程（:app 数据总控）"]
      UI["Compose UI · 六大工作页"]
      Store["共享数据服务（账号 / DPAPI 凭据 / 策略 / 历史）"]
      Discovery["设备发现（MuMu / 雷电 / 蓝叠）"]
    end

    subgraph Worker["每设备独立 Worker JVM × N"]
      Core["业务逻辑与七域事件内核（:core）"]
      Planner["双塔 ONNX 选队 · Path B 全局规划"]
      OCR["本地 PP-OCRv5 识别（:ocr）"]
      Device["ADB / Raw 截图 / MaaTouch（:device）"]
    end

    Platform["平台层（:platform · 数据目录 / DPAPI / 防睡眠 / 进程管理）"]
  end

  Emu["模拟器实例 × N（仅运行游戏）"]

  Supervisor <-->|"ControlSnapshot 控制通道"| Worker
  Supervisor --> Platform
  Worker --> Platform
  Core <--> Planner
  Core <--> OCR
  Core <--> Device
  Device <-->|"ADB / MaaTouch"| Emu
```

### 模块职责

| 模块 | 核心职责 |
| --- | --- |
| `:app` | Compose Desktop 界面、`SharedSupervisorModel` 总控、共享数据服务、战斗 ONNX 加载与每设备 Worker JVM 调度 |
| `:core` | 纯 Kotlin/JVM 业务与七域迷宫事件内核、Path B 全局收益规划、Room 持久化与领域资源（无 UI 框架依赖） |
| `:device` | ADB 工具探测、多模拟器端口发现、设备启动身份校验、Raw/PNG 截图采集与 MaaTouch 触控 |
| `:ocr` | 固定中文 PP-OCRv5 ONNX 异步识别、Skia 像素解码及离线样本评估框架 |
| `:platform` | 便携/用户数据目录解析、Windows DPAPI 凭据加密、防空闲睡眠与子进程生命周期管理 |

## 从源码构建

准备 **Windows x64** 环境与 **x64 JDK 21**，在仓库根目录执行：

```powershell
# 启动开发版桌面客户端
desktop\gradlew.bat -p desktop :app:run

# 运行跨模块日常验证（快档）
desktop\gradlew.bat -p desktop check

# 运行完整常规验证（含回放、UI 与集成测试）
desktop\gradlew.bat -p desktop check -Pfull

# 构建 Windows 便携版 ZIP 与 .sha256 校验文件（输出至 desktop/app/build/dist/）
desktop\gradlew.bat -p desktop :app:packagePortableZip
```

> [!NOTE]
> `:app:packagePortableZip` 会随应用镜像内置并逐文件按 SHA-256 校验 `LimingjieNN` 双塔 ONNX 战斗模型包。构建脚本默认读取同级 `../LimingjieNN` 仓库中的发布包，也可通过 `-PlimingjieNnBundleDir=<模型目录>` 或环境变量 `LIMINGJIE_NN_BUNDLE` 指定。

打包运行时验证（`-PincludePackagedRuntime`）、OCR 离线评估（`-PincludeOcrEval`）与调试探针说明见[开发说明](docs/DEVELOPMENT.md)。

## 文档导航

| 文档 | 内容摘要 |
| --- | --- |
| [使用指南](docs/USER-GUIDE.md) | 安装与校验、模拟器设置、账号与策略分享码、多设备快捷键、数据备份与排障 |
| [开发说明](docs/DEVELOPMENT.md) | Gradle 构建验证任务、模块与进程边界、配置持久化、日志诊断及维护约定 |
| [迷宫事件内核](docs/KERNEL_REFACTOR.md) | 七域事件状态机、事件扩展包加载机制与 `traceId` 因果落盘设计 |
| [已知限制与待办](docs/KNOWN_LIMITATIONS.md) | 平台运行边界、视觉/OCR 样本覆盖现状及待实机验证项 |
| [OCR 评估说明](desktop/ocr/evaluation/README.md) | PP-OCRv5 模型样本集、评估指标与离线对比报告生成方式 |
| [第三方声明](THIRD_PARTY_NOTICES.md) | 上游来源、开源运行库依赖、识别模型与游戏素材权利边界 |

## 相关项目与致谢

- **[黎明界NN（LimingjieNN）](https://github.com/Flysky701/LimingjieNN)**：配套的离线双塔战斗神经网络训练、Path B 全局结算分规划参考实现与 ONNX 模型发布仓库。
- **[wbero/limingjie-assistant](https://github.com/wbero/limingjie-assistant)**：Android 原作与本项目最初的核心业务基础，感谢原作者 wbero 的开发与开源。
- **[SatenRuiko10032/limingjie-assistant](https://github.com/SatenRuiko10032/limingjie-assistant)**：历史社区分支，曾参考合并商店重构、前排生存模式与执行流程修复。

其余参考项目（如 AutoPCR、LandosolRoster、priconne-database、MaaTouch 等）与完整第三方许可说明见[第三方声明](THIRD_PARTY_NOTICES.md)。

## 许可证

本项目自身贡献采用 [CC BY-NC-SA 4.0](LICENSE) 许可协议。第三方代码、运行库、识别模型与游戏素材的来源、版权归属与适用许可详见[第三方声明](THIRD_PARTY_NOTICES.md)。
