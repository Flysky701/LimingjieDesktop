package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.ShopPlanningPolicy
import kotlinx.serialization.Serializable

/**
 * 全局规则：所有「普通规则」方案及 NN / Path B 共用的流程与行为偏好。
 *
 * 独立于普通规则方案持久化；切换普通规则方案或导入分享码都不会覆盖此处的配置。
 * 所有字段默认值与校验边界与 [LabyrinthStrategySettings] 保持一致，运行期通过
 * [LabyrinthStrategySettings.withGlobalRules] 合成为完整的生效配置。
 */
@Serializable
data class LabyrinthGlobalRules(
    /** Per-guild opening picks replacing the shipped plan: guild id -> 3 slots of ordered candidate IDs. */
    val openingRosters: Map<Int, List<List<String>>> = emptyMap(),
    /** Boss battle composition mode. Single-team with immediate multi-team fallback is the product default. */
    val bossTeamMode: LabyrinthBossTeamMode = LabyrinthBossTeamMode.SINGLE_TEAM,
    /** Single-team Boss fallback: after configured retries are exhausted, retry in multi-team mode. */
    val singleBossFallbackToMultiAfterThreeFailures: Boolean = true,
    /** Number of "重新挑战" taps allowed in single-team Boss mode before switching to multi-team. */
    val singleBossRetryCountBeforeMulti: Int = 0,
    /** Opt-in reuse of a confirmed full team on the first attempt of a normal battle. */
    val normalBattleSkipTeamSelectionEnabled: Boolean = false,
    /** After the third failed combat attempt, abandon the run and start rerolling via the API. */
    val rerollAfterThreeBattleFailures: Boolean = true,
    val buyRelics: Boolean = true,
    val refreshShop: Boolean = true,
    val refreshFromArea: Int = 3,
    /** 事件自定义总开关；首次使用和旧配置缺字段时均关闭，关闭不会清除已保存分支。 */
    val eventCustomizationEnabled: Boolean = false,
    /** 已保存的事件自定义覆盖：运行事件名 -> 运行分支名，必须与 events.placeholder.json 逐字一致。 */
    val eventChoiceOverrides: Map<String, String> = LabyrinthStrategySettings.DEFAULT_EVENT_CHOICE_OVERRIDES,
    /** 特别装备模式；默认 [LabyrinthSpecialEquipmentMode.OFF]。 */
    val specialEquipmentMode: LabyrinthSpecialEquipmentMode = LabyrinthSpecialEquipmentMode.OFF,
    /** 需要自动穿戴特别装备的关卡类型；空集合在执行侧一律解释为「不执行」。 */
    val specialEquipmentKinds: Set<LabyrinthCombatKind> =
        setOf(LabyrinthCombatKind.EX, LabyrinthCombatKind.BOSS),
    /** 识别节拍：300 ms（每帧处理）或 500 ms（每 2 帧处理 1 帧）。 */
    val responseIntervalMillis: Int = DEFAULT_RESPONSE_INTERVAL_MILLIS,
) {
    /** 始终以默认分支补齐旧配置，再由用户保存的同名分支覆盖；供设置界面展示。 */
    fun configuredEventChoiceOverrides(): Map<String, String> =
        LabyrinthStrategySettings.DEFAULT_EVENT_CHOICE_OVERRIDES + eventChoiceOverrides

    /** 总开关仅控制目录内八事件的自定义分支；公会和石板固定规则由决策层独立处理。 */
    fun effectiveEventChoiceOverrides(): Map<String, String> =
        if (eventCustomizationEnabled) {
            configuredEventChoiceOverrides().filterKeys { it in LabyrinthCustomEventCatalog.supportedNames }
        } else emptyMap()

    /** 单一判据：本次战斗的关卡类型是否需要自动穿戴特别装备。 */
    fun autoEquipsSpecialEquipment(kind: LabyrinthCombatKind): Boolean =
        specialEquipmentMode == LabyrinthSpecialEquipmentMode.AUTO_EQUIP && kind in specialEquipmentKinds

    fun shopPlanningPolicy() = ShopPlanningPolicy(
        refreshEnabled = refreshShop,
        refreshFromArea = refreshFromArea,
        buyRelics = buyRelics,
    )

    /** First problem across every configured guild, named so the settings screen can show it. */
    fun openingRosterError(): String? = openingRosters.firstNotNullOfOrNull { (guildId, slots) ->
        val guild = LabyrinthOpeningRosterCatalog.configs[guildId]
            ?: return@firstNotNullOfOrNull "开局方案包含未知公会 $guildId"
        openingRosterOverrideError(slots)?.let { "${guild.guildName}：$it" }
    }

    fun validationError(): String? = when {
        specialEquipmentMode == LabyrinthSpecialEquipmentMode.AUTO_EQUIP && specialEquipmentKinds.isEmpty() ->
            LabyrinthStrategySettings.SPECIAL_EQUIPMENT_EMPTY_KINDS_ERROR
        responseIntervalMillis != RESPONSE_INTERVAL_FAST &&
            responseIntervalMillis != RESPONSE_INTERVAL_STANDARD ->
            "响应速度只有 $RESPONSE_INTERVAL_FAST ms 和 $RESPONSE_INTERVAL_STANDARD ms 两档"
        singleBossRetryCountBeforeMulti !in 0..10 -> "单队Boss重试次数必须在 0–10 之间"
        refreshFromArea !in 1..5 -> "商店刷新起始区域必须在 1–5 之间"
        openingRosterError() != null -> openingRosterError()
        eventChoiceOverrides.any { (event, choice) -> event.isBlank() || choice.isBlank() } ->
            "事件自定义的事件名和分支名不能为空"
        else -> null
    }

    /** 设置页「保存全局规则」按钮的启用判据：草稿校验通过、与已保存配置不同、且不在保存中。 */
    fun canSaveDraft(saved: LabyrinthGlobalRules, saving: Boolean): Boolean =
        !saving && validationError() == null && this != saved
}
