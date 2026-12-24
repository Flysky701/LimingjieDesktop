# 桌面开发与构建

`LimingjieDesktop` 是独立的 Windows 原生桌面项目。构建使用 x64 JDK 21。以下命令从仓库根目录执行。

| 任务 | 命令 |
| --- | --- |
| 启动开发版 | `desktop\gradlew.bat -p desktop :app:run` |
| 单个回归（按需替换模块和测试类） | `desktop\gradlew.bat -p desktop :app:test --tests '*测试类名'` |
| 跨模块日常验证（快档） | `desktop\gradlew.bat -p desktop check` |
| 扩大常规测试范围 | `desktop\gradlew.bat -p desktop check -Pfull` |
| 常规验证并测试打包进程 | `desktop\gradlew.bat -p desktop check -PincludePackagedRuntime` |
| 常规验证并评估 OCR | `desktop\gradlew.bat -p desktop check -PincludeOcrEval` |
| 仅打包进程验证 | `desktop\gradlew.bat -p desktop :app:packagedRuntimeTest` |
| 仅 OCR 评估 | `desktop\gradlew.bat -p desktop :ocr:evaluate` |
| 只打便携包 | `desktop\gradlew.bat -p desktop :app:packagePortableZip` |

`check` 运行各模块的快档检查，包括 `:core` 的业务逻辑测试和 OCR 模型完整性检查。`-Pfull` 启用 `:core` 的截图、回放和资源审计，也启用快档排除的应用集成、Compose UI、子进程和设备用例。用 `--tests` 单独运行这些用例时也需加上 `-Pfull`。`-PincludePackagedRuntime` 和 `-PincludeOcrEval` 分别把 `:app:packagedRuntimeTest` 和 `:ocr:evaluate` 加入 `check`，可与 `-Pfull` 组合。验证范围按影响选择，见 [项目执行约定](../AGENTS.md#精简约束)。

普通 `:app:test` 不生成应用镜像。`:app:packagedRuntimeTest` 默认构建含战斗模型的发布镜像，传入 `-PpackagedWorkerExecutable=<exe 绝对路径>` 可复用已有的可执行文件。

`:app:packagePortableZip` 生成应用镜像（`desktop/app/build/compose/binaries/main-release/app/LimingjieAssistant/`）以及便携 ZIP 和校验文件（`desktop/app/build/dist/`），并强制校验最终便携 ZIP 严格小于 `100 MB`（`100,000,000` 字节，满足 Gitee Release 单附件上限）。包内含 Java、识别模型、战斗模型和许可文件，打包时裁剪多平台依赖中其他平台的原生库并由 `ReleasePackageOptimizer` 做体积与启动优化。默认战斗模型由构建脚本指定，也可用 `-PlimingjieNnBundleDir=<模型目录>` 或 `LIMINGJIE_NN_BUNDLE` 覆盖，打包时核对模型文件的 SHA-256。成品自检入口 `--self-test` 使用独立数据目录检查运行环境，联网项仅执行 TLS 握手。参见 [应用构建脚本](../desktop/app/build.gradle.kts)和[运行环境自检](USER-GUIDE.md#日志与常见问题)。

## 模块与运行边界

| 模块 | 职责 |
| --- | --- |
| `:app` | Compose UI、共享数据服务与每设备独立 JVM。入口为 `Main.kt`，总控为 `SharedSupervisorModel`。 |
| `:core` | 纯 Kotlin/JVM 模块，负责桌面业务、迷宫内核、Room 持久化与资源，无 Compose、Lifecycle 或 `org.json` 依赖。 |
| `:device` | ADB、设备身份与签名、截图和 MaaTouch。断线停止任务，重连不自动恢复。 |
| `:ocr` | 固定 ONNX 模型、异步识别及独立评估。提交时复制调用方 Bitmap，关闭时释放资源。独立评估使用 `:core` 的匹配器。 |
| `:platform` | 数据目录、Windows DPAPI、防睡眠和进程管理。 |

- **进程隔离与控制通道**：主进程通过 `DesktopAppGraph(dataOnly = true)` 提供共享数据服务（账号、凭据、策略、历史）、设备发现和战斗模型状态检查；每台在线模拟器由独立的设备 Worker JVM（`dataOnly = false`）运行采集、OCR、任务和本地缓存。总控与 Worker 通过 `ControlSnapshot` 交换数据，`ControlModelCodec` 全量使用 Kotlin 编译期序列化（无 `kotlin-reflect` 依赖），保留既有字段与类型标签。`DesktopBindings` 每实例安装一次，退出按对象身份释放。
- **配置与持久化**：环境与界面偏好通过 `AtomicConfigStore<AppConfig>` 写入 `settings/app.json`，策略库与刷开局设置通过 `AtomicConfigStore<StrategyLibrary>` 写入 `settings/strategies.json`（共享数据模式下 Worker 使用主进程快照），账号凭据与 SDK 会话由主进程独立的 Windows DPAPI 存储按当前用户加密（Worker 按需取用并仅驻留内存）。配置原子替换、旧数据按需迁移、损坏时备份并提示；数据库使用 Room 与 `BundledSQLiteDriver`，损坏时先备份隔离再初始化。数据目录优先级和备份方式见 [数据与备份](USER-GUIDE.md#数据与备份)。
- **设备、识别与业务边界**：ADB 优先使用模拟器自带路径并支持手动指定；截图优先 Raw 并保留 PNG 回退；触控默认 MaaTouch 并保留 ADB 输入。动作前校验实际截图分辨率与实时前台包名，同账号与同 UID 由租约互斥，设备画像缺失时阻止对应登录。OCR 使用固定中文 PP-OCRv5 ONNX 模型（紧凑区域先整图识别、再尝试带边框检测识别，像素解码复用 Skia，回调返回 Swing 主线程，参见 [OCR 评估](../desktop/ocr/evaluation/README.md)）。迷宫会话由 `LabyrinthKernelBundle` 注册七个业务域（参见 [迷宫事件内核](KERNEL_REFACTOR.md)）；战斗估值通过 Kotlin 接口注入，禁用或校验失败时回退规则评分；Path B 数值与 Python 参考实现保持离线对齐（参见 [CrossLanguagePathBParityTest.kt](../desktop/core/src/test/kotlin/com/landosol/toolbox/labyrinth/kernel/planning/CrossLanguagePathBParityTest.kt)）。

## 日志与诊断

`AppLogger` 使用 `LogRedactor` 脱敏，交给 `RollingFileLogSink` 写入 `logs/app.log` 并按大小轮换。`UserLog` 将脱敏后的事件发布到 `RunTelemetryBus`，由总线写入同一进程日志。控制台条目及重复折叠保存在各设备实例。

进程内的 `LabyrinthDiagnosticsRecorder` 直接生成诊断 ZIP。`latest-snapshot.json` 包含最近的详细识别和独立快观察，`state-history.jsonl` 和 `fast/history.ndjson` 分别保留最多 600 条记录。诊断包包含 `process.log`、有内容时的 `user-console.log` 和已绑定的 `kernel/events.ndjson`。`manifest.json` 记录最近一次会话的 `traceId`，`incidents/` 下的无损 PNG 与采集时的 JSON 元数据成对存放，最多保留 10 条、合计 30 MiB。通过完整的 `traceId` 可查询同一运行的内核事件、进程日志和事故现场。参见 [迷宫事件内核](KERNEL_REFACTOR.md#因果与落盘)。

`DesktopReplayExportService` 将已保存的路线与通过校验的内核日志关联，统计可导出的回放和战斗样本，并生成匿名 `replays.jsonl`。

## 历史来源与维护边界

- 最初的业务代码源于 `wbero/limingjie-assistant`（基线 `b809b196988b019571caf5679ccf8d7ebb7f072d`），历史上合入过 `limingjie-assistant-copy`（`143d2b2115eeb2410cc0baf63334cb193b1fdd6d`）及 [SatenRuiko10032/limingjie-assistant](https://github.com/SatenRuiko10032/limingjie-assistant) PR #29；Android 兼容与上游自动同步已永久退役，更早的阶段记录保留在 Git 历史中。
- 变更数据库结构时须核对受影响版本、迁移 SQL、schema identity、设备画像与 UI 入口；保持横屏参考映射（1080p 与 720p 开放测试）和策略分享码 `LABY1.` 双向兼容。
- 外部参考遵守洁净实现与署名边界，`D:\WorkSpace\LimingjiePC` 保持只读参考，本机副本、原始素材及凭据不得进入 Git。参见 [项目执行约定](../AGENTS.md#参考来源与洁净实现)和 [第三方声明](../THIRD_PARTY_NOTICES.md)。

## 测试资料

OCR 评估使用仓库内的样本。报告 `ocr-eval.json` 和差异表 `ocr-eval-diff.tsv` 位于 `desktop/ocr/build/reports/`。参见 [OCR 样本清单](../desktop/ocr/evaluation/manifest.json)。

`src/probe` 中的手动探针（`:device:probeDevice`、`:app:probeGraph`）用于连接本机设备调试，不包含在常规 `test` / `check` 中。

## 维护入口

- [使用指南](USER-GUIDE.md) · [迷宫事件内核](KERNEL_REFACTOR.md) · [已知限制与待办](KNOWN_LIMITATIONS.md) · [OCR 评估](../desktop/ocr/evaluation/README.md)
- [角色与配队工具](../tools/role-team-review/README-combat-model.md) · [事件](../tools/role-team-review/README-events.md) · [EX/Boss](../tools/role-team-review/README-ex-mechanics.md)
