# 已知限制与待办

常见问题排查见 [使用指南](USER-GUIDE.md#日志与常见问题)；模块分工与验证命令见 [桌面开发与构建](DEVELOPMENT.md)。

## 后续验证与演进

Path B 路线/事件/商店/结算统一估值（[#4](https://github.com/Flysky701/LimingjieDesktop/issues/4)）、三至五图全局商店决策（[#5](https://github.com/Flysky701/LimingjieDesktop/issues/5)）、三图 Boss 一刀率与剩余秒数编队估值（[#6](https://github.com/Flysky701/LimingjieDesktop/issues/6)）以及官方路线求解状态预算与 Worker OOM 隔离均已合入生产链路，当前待验证与后续项如下：

- [ ] **Path B 离线对照与实机核对（[#8](https://github.com/Flysky701/LimingjieDesktop/issues/8)）**：用同一批地图与随机输入离线对照通关率、均分、52,000 达标率与耗时（覆盖余额跨 10,000、三图余额 7,205 购买/刷新/退店切换、事件失败保底、三图 Boss 一刀与两刀金币差，以及五图余额 1,820 差 400 分整排货选择）；并用实机回放核对退场扣票与结算时点、老虎机本金、事件战与免死计数，持续校准战斗预测与高置信失败难例。 [路线估分](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/kernel/planning/ScoreTargetGate.kt) · [事件估值](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthEventChoicePlanner.kt) · [商店策略](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthShopPolicy.kt) · [战斗评估](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/kernel/planning/ModelBattlePassEstimator.kt)
- [ ] **扩充 OCR 真实样本与视觉抽检**：补充角色奖励、边界帧和商店 OCR 实机样本，将固定评估集扩充至至少 80 条，并抽检地图节点绑定与视觉回退。 [OCR 评估](../desktop/ocr/evaluation/README.md)
- [ ] **按需迭代战斗模型（`LimingjieNN`）**：`LimingjieNN` 负责离线训练、Path B 参考实现与模型发布；按需为新数据库、分布偏移或十层多队玩法重训，发布前校验模型文件并运行桌面黄金用例。 [跨语言对齐用例](../desktop/core/src/test/kotlin/com/landosol/toolbox/labyrinth/kernel/planning/CrossLanguagePathBParityTest.kt)

## 待修复与验证问题

以下为 `desktop/core` 核心业务的实机回归清单。 [#7](https://github.com/Flysky701/LimingjieDesktop/issues/7)

| ID | 问题与当前修复摘要 | 状态与验证要求 |
| --- | --- | --- |
| **FIX-01** | **重挑战时序与挑战页回收**：[LabyrinthEntryRecognitionSession.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthEntryRecognitionSession.kt) 点击“重新挑战”后在进入新战斗前不重复累计战败；[SessionExpiryFrameTracker.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/automation/session/SessionExpiryFrameTracker.kt) 补齐编组取消、挑战页看图与撤退确认失效链 | 离线回放通过，待实机连续战败交接回归 |
| **FIX-02** | **慢加载时限与失败原因透传**：[LabyrinthEntryActionPlanner.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthEntryActionPlanner.kt) 为已识别加载/数据同步页提供单阶段 90s 预算且不扣未知页点击配额（总入口仍受 120s 约束）；[GameSessionResetWorkflow.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/automation/session/GameSessionResetWorkflow.kt) 与 [LabyrinthAutoRunWorkflow.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthAutoRunWorkflow.kt) 透传阶段失败原因并校验 `READY_FOR_NEXT_ROUND` | 离线回放通过，待实机慢速冷启动复测 |
| **FIX-03** | **结算宝箱衔接**：补充 `SCORE_RESULT` 后宝箱动画/结果及漏帧直达最终道具页的推进恢复 | 连续两局离线回放通过，待实机连续多局闭环 |
| **FIX-04** | **长耗时/多队 Boss 等待上限**：[LabyrinthEntryFrameProcessor.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/vision/LabyrinthEntryFrameProcessor.kt) 与 [LabyrinthBattleWaitPolicy.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthBattleWaitPolicy.kt) 监测 `BATTLE_IN_PROGRESS` 顶部 HUD，静止保持 5 分钟，持续进展按「最近进展 + 60s 停滞」顺延至 `5 + 3 × 队伍数` 分钟（8/11/14 分钟） | 离线测试通过，待实机多队 Boss 复测 |
| **FIX-05** | **路线恢复清空未知计时**：[LabyrinthEntryRecognitionSession.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthEntryRecognitionSession.kt) 在已识别路线页与弹窗清空旧 `postEntryUnknownSince`，保留连续未知 30s 保护 | 离线回放通过，待实机复核 |
| **FIX-06** | **普通战节点连点未确认**：曾因低置信（~0.405）语义补全误匹配，挪动视角切到高置信（0.940）拓扑匹配后恢复；已合入当前帧点击证据、弱候选限制、`FULL_COLUMN` 冲突列护栏与 `>= 0.45` 绑定门槛，并由进程内的 [LabyrinthDiagnosticsRecorder.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/debug/LabyrinthDiagnosticsRecorder.kt) 保留 10 槽 / 30 MiB 无损 PNG 事故现场，随诊断 ZIP 一并导出 | 视觉冗余与事故留存已离线回归，待实机抽检关闭 |
| **FIX-07** | **不足五人编组与重排去重**：[LabyrinthBattleTeamRecommendation.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthBattleTeamRecommendation.kt) 与 [LabyrinthRoleDecisionPolicy.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthRoleDecisionPolicy.kt) 统一单队 `minOf(5, resolved.size)` 及小池兜底（Boss 多队仍限 5 人、已失败阵容不重复），无可替换阵容立即按失败收口并将重试评估卸载至后台线程 | 离线回放通过，待实机复核 |
| **FIX-08** | **普通战一号位生存资格不足停滞**：[LabyrinthRoleDecisionPolicy.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthRoleDecisionPolicy.kt) 在 `10402` 触发空方案后空等 120s 停止；已合入第一层例外、前排生存门槛开关、355px 角色奖励锚框与 1088 特殊网格左外推校准 | 角色识别与离线单测已通过，待实机按原角色池复核 |
| **FIX-09** | **商店整店扫描行距偏差无法复核底行**：[LabyrinthShopRecognition.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/vision/LabyrinthShopRecognition.kt) 原按顶/底固定搜索槽位差（`283px`）估算 `rowPitchPixels`，实机 1080p 真实行距为 `381px`，导致无重叠 `FULL` 行的两行/三行商店底行几何行号超差、微调失败并报「商店货架位置或商品无法复核」；已改为按 `381px` 基准等比缩放并补齐 1080p/720p 两行与三行回归用例 | 离线单测已通过，待实机复核 |
| **FIX-10** | **全局商店模式遇三轮耗尽或无名印记商品阻塞超时**：[LabyrinthShopPolicy.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthShopPolicy.kt)、[LabyrinthShopScanController.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthShopScanController.kt)、[ShopDomainModule.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/kernel/shop/ShopDomainModule.kt)、[LabyrinthShopRefreshTransaction.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/LabyrinthShopRefreshTransaction.kt) 与 [LabyrinthShopItemResolver.kt](../desktop/core/src/main/kotlin/com/landosol/toolbox/labyrinth/vision/LabyrinthShopItemResolver.kt) 此前在全局整店模式下将三轮读取耗尽的相似遗物（如 `22002`）或超窗无名印记持续视为阻塞项，触发 20s 读取预算耗尽停机；已放行已耗尽/超窗槽位并保持未确认按钮与读取中阻断、禁止盲买、顶部全未确认安全退出及几何定位下的状态翻转合入 | 离线单测已通过，待实机复核 |

## 平台与运行限制

| 范围 | 限制说明 | 处理或规避 |
| --- | --- | --- |
| 发行包与签名 | 仅构建 Windows 10/11 x64 便携包，未做代码签名 | 核对 `.sha256` 后在 SmartScreen 提示中继续运行 |
| 分辨率、系统与触控 | 自动执行支持精确 **1920 × 1080** 与 **1280 × 720** 横屏、Android 8.0 及以上实例，迷宫地图拖拽依赖 `MaaTouch`，需隐藏 Android 内部虚拟导航栏并关闭「播放角色加入动画」 | 非支持尺寸（如 `1600 × 900` 或导航栏裁切）仅开放连接、预览与只读识别；低版本 Android 实例需新建兼容实例 |
| ADB 工具 | 发行包不内置 `adb.exe` | 自动优选高版本 `adb.exe` 并探测运行中的 MuMu、雷电、蓝叠实例，也可在设备页指定路径或下载 Platform Tools |
| MuMu 应用保活 | 开启后，ADB 截图可能一直停在开机主界面，导致游戏画面无法识别 | 在 MuMu 的「设备设置 → 其他」中关闭「应用保活」 |
| 渲染与电源 | 截图依赖模拟器持续渲染；防睡眠仅阻空闲睡眠 | 运行时勿最小化模拟器，避免手动睡眠、合盖或锁屏 |
| 节点树导出 | MuMu 部分系统设置页 `uiautomator` 可能返回空树 | 记录原因返回空结果，不影响常规截图与触控 |
| 网络与证书 | 支持系统固定代理与直连，不支持 PAC；使用自带 JRE 根证书库 | 企业中间人证书环境需排查 TLS 信任链 |
| 凭据与验证码 | 凭据通过 Windows DPAPI 绑定当前用户；B 服二次验证走默认浏览器 | 迁移用户/电脑后重填凭据；无默认浏览器时手动复制回环链接 |
| 过渡帧识别 | 标题页纯色过渡帧偶发误判 `UNKNOWN`/`BATTLE_FAILED` | 受稳定帧与冷却保护（桌面版仅聚焦黎明界，已裁剪会战模块） |
| OCR 样本覆盖 | 固定 PP-OCRv5 当前真值 **15/15** 通过，局内 α 币收支账本已弥补商店单点观测空白；距 80 条全覆盖目标仍有缺口 | 待实机补充角色奖励与边界帧样本，见 [OCR 评估](../desktop/ocr/evaluation/README.md) |
