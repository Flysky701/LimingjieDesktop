package com.landosol.toolbox.labyrinth

import com.landosol.toolbox.labyrinth.kernel.planning.PlanningBudget
import com.landosol.toolbox.labyrinth.kernel.planning.guildPairBranches
import com.landosol.toolbox.labyrinth.kernel.planning.degradation
import com.landosol.toolbox.labyrinth.kernel.planning.officialEventContinuation
import com.landosol.toolbox.labyrinth.kernel.planning.walletCurve
import com.landosol.toolbox.labyrinth.concurrent.LabyrinthFourThreadRuntime
import com.landosol.toolbox.gamedata.EventChoiceResource
import com.landosol.toolbox.labyrinth.vision.EntryPixelRect
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceObservation
import com.landosol.toolbox.labyrinth.vision.LabyrinthEventChoiceVisual
import com.landosol.toolbox.labyrinth.vision.LabyrinthArenaEvent
import com.landosol.toolbox.labyrinth.kernel.event.*
import com.landosol.toolbox.labyrinth.kernel.planning.LabyrinthRunPlanningContext
import com.landosol.toolbox.labyrinth.kernel.planning.OfficialRouteSolverBudgetExceededException
import com.landosol.toolbox.labyrinth.kernel.planning.BattleEncounterOrigin
import com.landosol.toolbox.labyrinth.kernel.planning.BattleIncomeRules
import com.landosol.toolbox.labyrinth.kernel.planning.EnhancementEffects
import com.landosol.toolbox.labyrinth.kernel.planning.EventBranchSpec
import com.landosol.toolbox.labyrinth.kernel.planning.EventOptionSpec
import com.landosol.toolbox.labyrinth.kernel.planning.officialEventTree
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateEventOptions
import com.landosol.toolbox.labyrinth.kernel.planning.battleValue
import com.landosol.toolbox.labyrinth.kernel.planning.evaluateRoleChoices
import com.landosol.toolbox.labyrinth.kernel.planning.exWinDeltaPts
import com.landosol.toolbox.labyrinth.kernel.planning.normalWinDeltaPts
import com.landosol.toolbox.labyrinth.kernel.planning.relicDeltaPts
import com.landosol.toolbox.labyrinth.kernel.planning.unitDeltaPts
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlin.math.max

@Serializable
sealed interface LabyrinthEventChoiceDecision {
    @Serializable
    @SerialName("Select")
    data class Select(
        val eventId: String,
        val choiceId: String,
        val label: String,
        val buttonRect: EntryPixelRect,
        val utility: Double,
        val explanation: String,
        /** False keeps the recommendation visible in Dry Run but forbids a live tap. */
        val actionSafe: Boolean,
        val safetyNote: String? = null,
        /** False means utility is only an internal placeholder, not an estimated reward. */
        val utilityEstimated: Boolean = true,
        val policyRuleId: String? = null,
        val ruleProvenance: String? = null,
        val planningSource: String? = null,
        val planningFingerprint: String? = null,
    ) : LabyrinthEventChoiceDecision

    @Serializable
    @SerialName("Wait")
    data class Wait(val reason: String) : LabyrinthEventChoiceDecision
}

data class LabyrinthEventEvaluation(
    val decision: LabyrinthEventChoiceDecision, val rules: GameEventRuleEvaluation,
    val primitives: Map<String, List<GameEventEffectPrimitive>>,
    val ruleProvenance: String? = null,
)

/** Android port of the event utility model used by role-team-review/index.html. */
class LabyrinthEventChoicePlanner(
    private val profiles: Map<String, LabyrinthRoleProfile>,
    private val optimizer: LabyrinthTeamOptimizer,
    private val strategy: LabyrinthStrategySettings = LabyrinthStrategySettings(),
    private val extensionPack: KernelEventExtensionPack,
    private val catalogRegistry: GameEventCatalogRegistry? = null,
    private val ruleProvenance: Map<String, String> = emptyMap(),
) {
    constructor(profiles: Map<String, LabyrinthRoleProfile>, optimizer: LabyrinthTeamOptimizer,
                strategy: LabyrinthStrategySettings = LabyrinthStrategySettings()) :
        this(profiles, optimizer, strategy, KernelEventExtensionPack(), null)

    fun withExtensionPack(pack: KernelEventExtensionPack) = withExtensionPack(pack, emptyMap())
    fun withExtensionPack(pack: KernelEventExtensionPack, ruleProvenance: Map<String, String>) =
        LabyrinthEventChoicePlanner(profiles, optimizer, strategy, pack, catalogRegistry, ruleProvenance)

    fun provenanceFor(ruleId: String?): String? = when {
        ruleId == null -> null
        ruleId.startsWith("builtin/") -> "builtin#$ruleId"
        else -> ruleProvenance[ruleId]
    }
    private val engine = GameEventRuleEngine(extensionPack.rules + GameEventRuleEngine.buildDefaultRules(strategy))
    private val patches = extensionPack.overlay.events.associateBy { it.id }

    internal fun ruleEvaluation(observation: LabyrinthEventChoiceObservation, acquired: Set<String>,
        context: LabyrinthRoleDecisionContext, stacks: Map<LabyrinthRelicMark, Int>, rejected: Set<String>,
        alphaCoin: Int? = null): GameEventRuleEvaluation {
        val event = observation.event
        val patch = patches[event.id]
        return engine.evaluate(GameEventContext(event.id, patch?.familyId ?: catalogRegistry?.familyId(event.id)
            ?: GameEventCatalogRegistry.builtinFamily(event.id), event.name, event.area, observation.rawText,
            observation.catalogMatched, acquired, stacks, context.defenseMarkStacks, context.targetCount, alphaCoin,
            event.choices.size, observation.choices.filter { it.enabledConfidence >= MINIMUM_ENABLED_BUTTON_CONFIDENCE }
                .map { it.choice.id }.toSet(), rejected, patch?.tags.orEmpty() + catalogRegistry?.tags(event.id).orEmpty()))
    }

    fun evaluate(observation: LabyrinthEventChoiceObservation, acquiredCharacterIds: Set<String>,
        context: LabyrinthRoleDecisionContext, relicStacks: Map<LabyrinthRelicMark, Int>,
        rejectedChoiceIds: Set<String> = emptySet(), alphaCoin: Int? = null,
        planningContext: LabyrinthRunPlanningContext? = null): LabyrinthEventEvaluation {
        val rules = ruleEvaluation(observation, acquiredCharacterIds, context, relicStacks, rejectedChoiceIds, alphaCoin)
        return LabyrinthEventEvaluation(choose(observation, acquiredCharacterIds, context, relicStacks, rejectedChoiceIds, rules, planningContext, alphaCoin ?: planningContext?.alphaRupee),
            rules, observation.event.choices.associate { it.id to effects(observation.event.id, it) },
            provenanceFor(rules.rule?.id).takeIf { observation.catalogMatched })
    }

    private fun explicitEffects(eventId: String, choice: EventChoiceResource): List<GameEventEffectPrimitive> =
        patches[eventId]?.choices?.find { it.id == choice.id }?.effects.orEmpty().ifEmpty {
            catalogRegistry?.effects(eventId, choice.id).orEmpty()
        }

    private fun effects(eventId: String, choice: EventChoiceResource) = explicitEffects(eventId, choice).ifEmpty {
        GameEventEffectParser.parse(choice.description, choice.conditionType, choice.conditionValue).primitives
    }

    internal fun policyChoice(policyId: String, choice: EventChoiceResource?, observation: LabyrinthEventChoiceObservation,
        acquired: Set<String>, rejected: Set<String>, planningContext: LabyrinthRunPlanningContext? = null, balance: Int? = planningContext?.alphaRupee): LabyrinthEventChoiceDecision {
        val visual = choice?.let { currentVisual(observation, it) }
            ?: return LabyrinthEventChoiceDecision.Wait("规则 $policyId 缺少唯一的当前帧按钮")
        return revalidateDecision(LabyrinthEventChoiceDecision.Select(observation.event.id, visual.choice.id,
            visual.choice.name, visual.buttonRect, 0.0, "按规则 $policyId 选择", false,
            utilityEstimated = false, policyRuleId = policyId,
            ruleProvenance = provenanceFor(policyId).takeIf { observation.catalogMatched }), observation, acquired, rejected, planningContext, balance)
    }
    private data class EstimateKey(
        val event: com.landosol.toolbox.gamedata.EventResource, val acquired: Set<String>,
        val context: LabyrinthRoleDecisionContext, val relicStacks: Map<LabyrinthRelicMark, Int>, val catalogRevision: Long,
        val planningFingerprint: String?,
    )
    private val evaluationCache = linkedMapOf<EstimateKey, List<EvaluatedChoice>>()

    fun decide(
        observation: LabyrinthEventChoiceObservation,
        acquiredCharacterIds: Set<String>,
        context: LabyrinthRoleDecisionContext,
        relicStacks: Map<LabyrinthRelicMark, Int>,
        /**
         * Options already tapped on this visit that left the page unchanged. The game renders a
         * cost-gated option in the same blue as a free one (2026-09-21 screenshot: 1,550 coins in
         * hand, two options priced 消耗2000, all three buttons blue), so pixels cannot predict the
         * refusal -- only the refusal itself can. Retiring them turns a hang into the next choice.
         */
        rejectedChoiceIds: Set<String> = emptySet(),
        planningContext: LabyrinthRunPlanningContext? = null,
    ): LabyrinthEventChoiceDecision = choose(observation, acquiredCharacterIds, context, relicStacks, rejectedChoiceIds,
        ruleEvaluation(observation, acquiredCharacterIds, context, relicStacks, rejectedChoiceIds), planningContext)

    private fun choose(observation: LabyrinthEventChoiceObservation, acquiredCharacterIds: Set<String>,
        context: LabyrinthRoleDecisionContext, relicStacks: Map<LabyrinthRelicMark, Int>,
        rejectedChoiceIds: Set<String>, evaluation: GameEventRuleEvaluation,
        planningContext: LabyrinthRunPlanningContext?, balance: Int? = planningContext?.alphaRupee): LabyrinthEventChoiceDecision {
        val event = observation.event
        if (!observation.catalogMatched) {
            val choice = event.choices.sortedBy { it.slot }.firstOrNull {
                it.id !in rejectedChoiceIds && (currentVisual(observation, it)?.enabledConfidence ?: 0.0) >= MINIMUM_ENABLED_BUTTON_CONFIDENCE &&
                    extensionPack.unknownEventPolicy.allows(it)
            } ?: return LabyrinthEventChoiceDecision.Wait("未收录事件，等待可确认的选项：" + extensionPack.unknownEventPolicy)
            return policyChoice(extensionPack.unknownEventPolicy.name, choice, observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance)
        }
        val rule = evaluation.rule
        val externalRule = rule?.takeUnless { it.id.startsWith("builtin/") }
        if (externalRule != null) {
            val choice = when (val action = externalRule.action) {
                is GameEventRuleAction.SelectByChoiceId -> event.choices.singleOrNull { it.id == action.choiceId }
                is GameEventRuleAction.SelectByChoiceName -> event.choices.singleOrNull { it.name == action.name }
                is GameEventRuleAction.SelectBySlot -> event.choices.singleOrNull { it.slot == action.slot }
                is GameEventRuleAction.SelectByChoiceRegex -> event.choices.singleOrNull { Regex(action.pattern).containsMatchIn(it.name) }
                is GameEventRuleAction.WaitWithReason -> return LabyrinthEventChoiceDecision.Wait(action.reason)
                GameEventRuleAction.UseUtilityModel -> null
            }
            if (externalRule.action != GameEventRuleAction.UseUtilityModel)
                return policyChoice(externalRule.id, choice, observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance)
        }
        val officialEventId = if (planningContext?.enabled == true) {
            officialEventIdFor(event.id, planningContext.currentArea)
        } else null
        if (officialEventId != null && planningContext != null) {
            return chooseOfficialEvent(observation, officialEventId, acquiredCharacterIds, rejectedChoiceIds, planningContext,
                strategy.effectiveEventChoiceOverrides()[event.name].takeIf { externalRule == null })
        }
        val fixedId = (rule?.action as? GameEventRuleAction.SelectByChoiceId)?.choiceId?.takeIf { externalRule == null }
        if (fixedId != null && event.id == "1107") {
            // Independent fixed policy: retain upstream OCR, never choose the paid branches.
            // This rule applies regardless of the event-customization switch.
            if (event.name != "发现了不可思议的石板！要怎么办？") {
                return LabyrinthEventChoiceDecision.Wait("石板事件名称与目录不一致")
            }
            val visual = observation.choices.singleOrNull {
                it.choice.id == fixedId && it.choice.slot == 1 &&
                    it.choice.name == "摸一下 应该没关系吧？"
            } ?: return LabyrinthEventChoiceDecision.Wait("石板固定左分支没有有效按钮映射")
            if (!observation.trusted || observation.stableFrames < 2) {
                return LabyrinthEventChoiceDecision.Wait("石板事件尚未连续稳定确认")
            }
            if (visual.choice.id in rejectedChoiceIds) {
                return LabyrinthEventChoiceDecision.Wait("石板左分支已点击且页面未变化，不改选其他分支")
            }
            if (!(visual.enabledConfidence >= MINIMUM_ENABLED_BUTTON_CONFIDENCE)) {
                return LabyrinthEventChoiceDecision.Wait("石板左按钮当前不可用，不改选其他分支")
            }
            return LabyrinthEventChoiceDecision.Select(
                eventId = event.id,
                choiceId = visual.choice.id,
                label = visual.choice.name,
                buttonRect = visual.buttonRect,
                utility = 0.0,
                explanation = "石板固定选择左分支，不比较收益，不选择消费2000的分支",
                actionSafe = true,
                ruleProvenance = provenanceFor(rule?.id),
            )
        }
        val fixedGuildChoice = fixedGuildChoiceFor(event.id)
        if (fixedGuildChoice != null && fixedId == fixedGuildChoice.first) {
            // Retain upstream full OCR to distinguish the four identically titled guild events.
            // Fixed choices are independent of customization and never use role-pool ranking.
            if (event.name != "这里是公会管理协会！请问要找什么样的伙伴？") {
                return LabyrinthEventChoiceDecision.Wait("公会事件名称与目录不一致")
            }
            val (choiceId, slot, name) = fixedGuildChoice
            val visual = observation.choices.singleOrNull {
                it.choice.id == choiceId && it.choice.slot == slot && it.choice.name == name
            } ?: return LabyrinthEventChoiceDecision.Wait("公会固定分支没有有效按钮映射")
            if (!observation.trusted || observation.stableFrames < 2) {
                return LabyrinthEventChoiceDecision.Wait("公会事件尚未连续稳定确认")
            }
            if (choiceId in rejectedChoiceIds) {
                return LabyrinthEventChoiceDecision.Wait("公会固定分支已点击且页面未变化，不改选其他分支")
            }
            if (!(visual.enabledConfidence >= MINIMUM_ENABLED_BUTTON_CONFIDENCE)) {
                return LabyrinthEventChoiceDecision.Wait("公会固定分支按钮当前不可用，不改选其他分支")
            }
            return LabyrinthEventChoiceDecision.Select(
                eventId = event.id,
                choiceId = choiceId,
                label = name,
                buttonRect = visual.buttonRect,
                utility = 0.0,
                explanation = "公会固定选择：$name；不比较角色收益",
                actionSafe = true,
                ruleProvenance = provenanceFor(rule?.id),
            )
        }
        if (event.id == LabyrinthArenaEvent.ID) {
            // Title OCR establishes the family, not a numeric reward variant. Never estimate
            // rewards using an invented regional id; select the saved branch directly.
            val name = (rule?.action as? GameEventRuleAction.SelectByChoiceName)?.name
                ?: return LabyrinthEventChoiceDecision.Wait("斗技场自定义未配置，等待完整事件识别")
            if (name !in setOf(LabyrinthArenaEvent.NORMAL, LabyrinthArenaEvent.EXTREME)) {
                return LabyrinthEventChoiceDecision.Wait("斗技场自定义分支无效")
            }
            val available = observation.choices.filter {
                it.choice.id !in rejectedChoiceIds &&
                    it.enabledConfidence >= MINIMUM_ENABLED_BUTTON_CONFIDENCE
            }
            val visual = available.firstOrNull { it.choice.name == name }
                ?: available.minByOrNull { it.choice.slot }
                ?: return LabyrinthEventChoiceDecision.Wait("斗技场没有当前可用且未拒绝的按钮")
            val configured = visual.choice.name == name
            return LabyrinthEventChoiceDecision.Select(
                eventId = LabyrinthArenaEvent.ID,
                choiceId = visual.choice.id,
                label = visual.choice.name,
                buttonRect = visual.buttonRect,
                utility = 0.0,
                explanation = if (configured) "按事件自定义选择（四区域统一）"
                    else "自定义按钮不可用，回退到可用分支（不估计区域奖励）",
                actionSafe = observation.trusted && observation.stableFrames >= 2 &&
                    observation.choices.size == 2 &&
                    observation.choices.all { it.buttonConfidence >= 0.12 } &&
                    observation.choices.map { it.choice.id }.toSet() ==
                        LabyrinthArenaEvent.event.choices.map { it.id }.toSet(),
                safetyNote = if (!observation.trusted) "斗技场标题尚未连续稳定确认" else null,
                ruleProvenance = provenanceFor(rule?.id),
            )
        }
        if (event.choices.isEmpty()) return LabyrinthEventChoiceDecision.Wait("事件${event.id}没有可选项")
        if (rejectedChoiceIds.isNotEmpty() && event.choices.all { it.id in rejectedChoiceIds }) {
            return LabyrinthEventChoiceDecision.Wait(
                "事件${event.id}的${event.choices.size}个选项都已点击且页面未变化，没有可执行选项",
            )
        }
        // A valid saved choice already settles the ranking. Do not enumerate role profiles or
        // estimate random rewards/continuations just to select the same configured branch.
        val overrideChoice = (rule?.action as? GameEventRuleAction.SelectByChoiceName)?.name
            ?.let { name -> event.choices.singleOrNull { it.name == name } }
        val overrideVisual = overrideChoice?.let { currentVisual(observation, it) }
        if (overrideChoice != null && overrideVisual != null &&
            overrideVisual.enabledConfidence >= MINIMUM_ENABLED_BUTTON_CONFIDENCE &&
            overrideChoice.id !in rejectedChoiceIds) {
            return revalidateDecision(
                LabyrinthEventChoiceDecision.Select(
                    eventId = event.id,
                    choiceId = overrideChoice.id,
                    label = overrideChoice.name,
                    buttonRect = overrideVisual.buttonRect,
                    utility = 0.0,
                    explanation = "按自定义选择，未做自动收益估值",
                    actionSafe = false,
                    utilityEstimated = false,
                    ruleProvenance = provenanceFor(rule?.id),
                ), observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance,
            )
        }
        val fixedCookingChoice = fixedCookingStageChoiceFor(event.id)
        if (fixedCookingChoice != null) {
            val (choiceId, slot, name) = fixedCookingChoice
            if (event.choices.size != 2) {
                return LabyrinthEventChoiceDecision.Wait("料理阶段选项数量与目录不一致")
            }
            val visual = observation.choices.singleOrNull {
                it.choice.id == choiceId && it.choice.slot == slot && it.choice.name == name
            } ?: return LabyrinthEventChoiceDecision.Wait("料理阶段固定分支没有有效按钮映射")
            return revalidateDecision(
                LabyrinthEventChoiceDecision.Select(
                    eventId = event.id,
                    choiceId = choiceId,
                    label = name,
                    buttonRect = visual.buttonRect,
                    utility = 0.0,
                    explanation = "料理${if (event.id == "2315") "第二" else "第三"}阶段固定选择左分支，不比较收益",
                    actionSafe = false,
                    utilityEstimated = false,
                    ruleProvenance = provenanceFor(externalRule?.id),
                ), observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance,
            )
        }
        // Cooking round one has exactly one branch. There is nothing to compare, so do not
        // enumerate the later cooking chain or estimate its rewards; the live frame still has to
        // pass the same trust, stability, rejection and enabled-button checks.
        if (event.id == "1315" && event.choices.size == 1) {
            val onlyChoice = event.choices.single()
            val visual = currentVisual(observation, onlyChoice)
                ?: return LabyrinthEventChoiceDecision.Wait("料理第一轮唯一选项没有有效按钮映射")
            return revalidateDecision(
                LabyrinthEventChoiceDecision.Select(
                    eventId = event.id,
                    choiceId = onlyChoice.id,
                    label = onlyChoice.name,
                    buttonRect = visual.buttonRect,
                    utility = 0.0,
                    explanation = "料理第一轮为单项事件，直接选择唯一分支，不估算后续收益",
                    actionSafe = false,
                    utilityEstimated = false,
                    ruleProvenance = provenanceFor(externalRule?.id),
                ), observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance,
            )
        }
        val onlyChoice = event.choices.filter { choice ->
            choice.id !in rejectedChoiceIds &&
                (currentVisual(observation, choice)?.enabledConfidence ?: 0.0) >= MINIMUM_ENABLED_BUTTON_CONFIDENCE
        }.singleOrNull()
        if (onlyChoice != null && planningContext?.enabled == true) {
            val visual = requireNotNull(currentVisual(observation, onlyChoice))
            return revalidateDecision(LabyrinthEventChoiceDecision.Select(event.id, onlyChoice.id, onlyChoice.name,
                visual.buttonRect, 0.0, "只有一个可选按钮", false, utilityEstimated = false,
                planningSource = pathBSource(false)), observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance)
        }
        val canonicalAcquired = acquiredCharacterIds.map(::canonicalLabyrinthRoleId).toSet()
        val planning = planningContext?.takeIf { it.enabled }
        val cacheKey = EstimateKey(event, canonicalAcquired, context, relicStacks.toMap(),
            catalogRegistry?.revision ?: 0L, planning?.cacheFingerprint)
        val ranked = evaluationCache.getOrPut(cacheKey) {
            fun estimate(planning: LabyrinthRunPlanningContext?, localOnly: Boolean = false): List<EvaluatedChoice> {
                val evaluation = EvaluationContext(canonicalAcquired, context, relicStacks, planning, event.id, localOnly)
                return event.choices.map { choice ->
                    evaluation.usedModel = false
                    val explicit = explicitEffects(event.id, choice)
                    val utility = if (explicit.isNotEmpty()) parsedUtility(explicit, evaluation)
                        else optionUtility(choice.id.toIntOrNull(), evaluation, mutableSetOf()) {
                            parsedUtility(effects(event.id, choice), evaluation)
                        }
                    val source = planning?.let { pathBSource(evaluation.usedModel) }
                    val detail = if (source == null) utility.detail
                        else "预计收益 ${"%.1f".format(utility.value)} 分；${utility.detail}"
                    EvaluatedChoice(choice, utility.value, detail, source)
                }
            }
            val estimates = try {
                planning?.let { tryPathB { estimate(it) } } ?: estimate(null)
            } catch (limit: OfficialRouteSolverBudgetExceededException) {
                val reason = limit.degradation("事件${event.id}")
                estimate(planning, localOnly = true).map { it.copy(detail = "$reason，${it.detail}", planningSource = reason) }
            }
            estimates.sortedWith(
                compareByDescending<EvaluatedChoice>(EvaluatedChoice::utility)
                    .thenBy { it.choice.slot },
            ).also {
                if (evaluationCache.size >= MAX_CACHE_ENTRIES) {
                    evaluationCache.remove(evaluationCache.keys.first())
                }
            }
        }
        // An unavailable/invalid override uses the original utility order, not a forced slot.
        // Only unique catalog-consistent current mappings can make a recommendation actionable.
        val visualsByChoiceId = event.choices.associate { it.id to currentVisual(observation, it) }
        val selectable = ranked.filterNot { it.choice.id in rejectedChoiceIds }.ifEmpty { ranked }
        // Use bright blue: disabled choices can still have strong layout-blue evidence.
        val best = selectable.firstOrNull { evaluated ->
            visualsByChoiceId[evaluated.choice.id]
                ?.enabledConfidence
                ?.let { it >= MINIMUM_ENABLED_BUTTON_CONFIDENCE }
                ?: false
        } ?: selectable.first()
        val visual = currentVisual(observation, best.choice)
            ?: return LabyrinthEventChoiceDecision.Wait("事件${event.id}推荐项${best.choice.id}没有唯一有效按钮映射")
        return revalidateDecision(
            LabyrinthEventChoiceDecision.Select(
                eventId = event.id,
                choiceId = best.choice.id,
                label = best.choice.name,
                buttonRect = visual.buttonRect,
                utility = best.utility,
                explanation = best.detail,
                actionSafe = false,
                policyRuleId = externalRule?.id,
                ruleProvenance = provenanceFor(externalRule?.id),
                planningSource = best.planningSource,
            ), observation, acquiredCharacterIds, rejectedChoiceIds, planningContext, balance,
        )
    }

    /**
     * Rebinds a completed semantic decision to current evidence without estimating any rewards.
     * The caller must separately enforce scene/session identity and post-ready frame freshness.
     * Never reuse the cached actionSafe flag: trust, usability and rejection can all change.
     */
    fun revalidateDecision(
        decision: LabyrinthEventChoiceDecision,
        observation: LabyrinthEventChoiceObservation,
        acquiredCharacterIds: Set<String>,
        rejectedChoiceIds: Set<String>,
        planningContext: LabyrinthRunPlanningContext? = null,
        balance: Int? = planningContext?.alphaRupee,
    ): LabyrinthEventChoiceDecision {
        if (decision is LabyrinthEventChoiceDecision.Wait) return decision
        decision as LabyrinthEventChoiceDecision.Select
        val event = observation.event
        if (decision.eventId != event.id) {
            return LabyrinthEventChoiceDecision.Wait("事件${decision.eventId}推荐已失效，当前事件为${event.id}")
        }
        val choice = event.choices.singleOrNull { it.id == decision.choiceId }
            ?: return LabyrinthEventChoiceDecision.Wait("事件${event.id}推荐项${decision.choiceId}目录映射缺失或歧义")
        if (choice.name != decision.label) {
            return LabyrinthEventChoiceDecision.Wait("事件${event.id}推荐项${decision.choiceId}名称与目录不一致")
        }
        val visual = currentVisual(observation, choice)
            ?: return LabyrinthEventChoiceDecision.Wait("事件${event.id}推荐项${decision.choiceId}没有唯一有效最新按钮映射")
        // Fixed guild/slate policies intentionally do not perform role-pool estimation or require
        // owned profile coverage. Revalidation must not silently reintroduce that old gate.
        val guildChoice = fixedGuildChoiceFor(event.id)
        val officialEventId = officialEventIdFor(event.id, planningContext?.currentArea ?: event.area)
        val official = decision.planningSource?.startsWith("PathB") == true && officialEventId != null
        if (official && planningContext?.enabled == true && decision.planningFingerprint != planningContext.cacheFingerprint) {
            return chooseOfficialEvent(observation, officialEventId, acquiredCharacterIds, rejectedChoiceIds, planningContext,
                strategy.effectiveEventChoiceOverrides()[event.name])
        }
        val cost = when (choice.id) {
            "11071", "11072", "23161" -> 2000
            "33161" -> 4000
            else -> 0
        }
        val affordable = event.id != choice.id.dropLast(1) || cost <= 0 ||
            (if (official) (balance ?: 0) >= cost else balance == null || balance >= cost)
        if (official) {
            val expectedSlot = if (event.id == LabyrinthArenaEvent.ID) {
                when (choice.id) {
                    "arena.normal" -> 1
                    "arena.extreme" -> 2
                    else -> -1
                }
            } else {
                choice.id.toIntOrNull()?.let { screenSlot(officialEventId, it) } ?: -1
            }
            if (expectedSlot != choice.slot) return LabyrinthEventChoiceDecision.Wait("当前选项位置与目录不一致")
        }
        if (!official && decision.policyRuleId == null && event.id == "1107" && (event.name != "发现了不可思议的石板！要怎么办？" ||
                choice.id != "11073" || choice.slot != 1 || choice.name != "摸一下 应该没关系吧？")) {
            return LabyrinthEventChoiceDecision.Wait("石板固定分支与当前目录不一致")
        }
        if (!official && decision.policyRuleId == null && guildChoice != null && (event.name != "这里是公会管理协会！请问要找什么样的伙伴？" ||
                choice.id != guildChoice.first || choice.slot != guildChoice.second || choice.name != guildChoice.third)) {
            return LabyrinthEventChoiceDecision.Wait("公会固定分支与当前目录不一致")
        }
        if (event.id == LabyrinthArenaEvent.ID) {
            if (event.name != LabyrinthArenaEvent.NAME ||
                event.choices.sortedBy { it.slot }.map { Triple(it.id, it.slot, it.name) } !=
                    LabyrinthArenaEvent.event.choices.sortedBy { it.slot }.map { Triple(it.id, it.slot, it.name) } ||
                observation.choices.size != 2 || event.choices.any { currentVisual(observation, it) == null }) {
                return LabyrinthEventChoiceDecision.Wait("斗技场最新双选按钮映射缺失或歧义")
            }
        }
        val trusted = observation.trusted && observation.stableFrames >= 2
        val buttonEnabled = visual.enabledConfidence >= MINIMUM_ENABLED_BUTTON_CONFIDENCE
        val rejected = choice.id in rejectedChoiceIds
        val arenaLayoutSafe = event.id != LabyrinthArenaEvent.ID ||
            observation.choices.all { it.buttonConfidence >= 0.12 }
        val rolePoolChoice = guildChoice == null && choice.id.toIntOrNull() in ROLE_CLASS_BY_CHOICE
        val missingOwnedProfiles = if (rolePoolChoice) acquiredCharacterIds
            .map(::canonicalLabyrinthRoleId).toSet().filterNot(profiles::containsKey) else emptyList()
        val safetyNote = when {
            !trusted -> "事件文字尚未连续稳定确认"
            rejected -> "选项${choice.id}已点击且页面未变化，不再重复点击"
            !buttonEnabled ->
                "推荐按钮为灰蓝不可用状态(亮蓝${"%.2f".format(visual.enabledConfidence)})，通常是金币或条件不足"
            !affordable -> "余额尚未确认或不足 $cost"
            !arenaLayoutSafe -> "斗技场双选按钮尚未完整确认"
            missingOwnedProfiles.isNotEmpty() -> "已有角色资料缺失：${missingOwnedProfiles.sorted().joinToString()}"
            else -> null
        }
        return decision.copy(
            buttonRect = visual.buttonRect,
            actionSafe = trusted && buttonEnabled && !rejected && affordable && arenaLayoutSafe && missingOwnedProfiles.isEmpty(),
            safetyNote = safetyNote,
        )
    }

    private val plannedEventIds = setOf(1101, 1102, 1103, 1104, 1105, 1107, 1108, 1109, 1110, 1111, 1112, 1113, 1117,
        1315, 2315, 3315, 1316, 2316, 3316)

    private fun officialEventIdFor(eventId: String, area: Int): Int? = when (eventId) {
        LabyrinthArenaEvent.ID -> when (area) {
            1 -> 1105
            2 -> 1109
            3 -> 1113
            4, 5 -> 1117
            else -> null
        }
        else -> eventId.toIntOrNull()?.takeIf { it in plannedEventIds }
    }

    private fun screenSlot(event: Int, choice: Int): Int = when (event) {
        1107 -> 4 - choice % 10
        1108, 2315, 3315, 2316, 3316 -> 3 - choice % 10
        else -> choice % 10
    }

    private fun chooseOfficialEvent(observation: LabyrinthEventChoiceObservation, id: Int, owned: Set<String>,
                                    rejected: Set<String>, planning: LabyrinthRunPlanningContext,
                                    overrideName: String?): LabyrinthEventChoiceDecision {
        val event = observation.event
        val symbolicArena = event.id == LabyrinthArenaEvent.ID
        fun choiceIdForOption(optionChoiceId: Int): String = if (symbolicArena) {
            if (optionChoiceId % 10 == 1) "arena.normal" else "arena.extreme"
        } else optionChoiceId.toString()
        fun slotForOption(optionChoiceId: Int): Int = if (symbolicArena) {
            if (optionChoiceId % 10 == 1) 1 else 2
        } else screenSlot(id, optionChoiceId)
        val checkpoint = LabyrinthFourThreadRuntime.currentToken()?.let { it::checkpoint }
        val state = planning.planningState(owned.mapTo(sortedSetOf(), ::canonicalLabyrinthRoleId)).copy(checkCancelled = checkpoint)
        val legalByOptionId = linkedMapOf<Int, EventChoiceResource>()
        for (option in officialEventTree(1.0, 1.0, false).getValue(id)) {
            val expectedId = choiceIdForOption(option.choiceId)
            val expectedSlot = slotForOption(option.choiceId)
            val choice = event.choices.singleOrNull { it.id == expectedId && it.slot == expectedSlot }
                ?.takeIf {
                    it.id !in rejected && (currentVisual(observation, it)?.enabledConfidence ?: 0.0) >= MINIMUM_ENABLED_BUTTON_CONFIDENCE &&
                        (planning.alphaRupee ?: 0) >= option.conditionValue
                }
            if (choice != null) legalByOptionId[option.choiceId] = choice
        }
        val legal = legalByOptionId.values.toList()
        if (legal.isEmpty()) return LabyrinthEventChoiceDecision.Wait("没有满足余额及按钮条件的选项")
        fun select(choice: EventChoiceResource, utility: Double, explanation: String, source: String, estimated: Boolean) =
            revalidateDecision(LabyrinthEventChoiceDecision.Select(event.id, choice.id, choice.name,
                requireNotNull(currentVisual(observation, choice)).buttonRect, utility, explanation, false,
                utilityEstimated = estimated, planningSource = source, planningFingerprint = planning.cacheFingerprint),
                observation, owned, rejected, planning)
        val configured = legal.singleOrNull { it.name == overrideName }
        (configured ?: legal.singleOrNull())?.let {
            return select(it, 0.0, if (configured != null) "按自定义选择" else "只有一个满足条件的按钮", pathBSource(false), false)
        }

        var eventModel = false
        fun winRate(ex: Boolean): Double = planning.eventExam?.takeIf { exam ->
            id * 10 + (if (ex) 2 else 1) in BATTLE_REWARDS &&
            exam.origin == BattleEncounterOrigin.EVENT &&
                (exam.eventInstance == event.id || exam.eventInstance == id.toString()) &&
                exam.isEx == ex && !exam.isBoss && exam.area == planning.currentArea
        }?.let { planning.passEstimator?.estimate(state, it)?.pPass }?.also { eventModel = true }
            ?: (if (ex) strategy.extremeWinRate else strategy.normalWinRate) / 100.0
        val tree = officialEventTree(winRate(false), winRate(true), 40009 in state.relicIds, 41 in state.enhanceNodeIds.orEmpty())
        val teamContext = LabyrinthRoleDecisionContext(state.markStacks.getOrDefault(LabyrinthRelicMark.DEFENSE, 0),
            currentArea = state.currentArea)
        val lead = if (id in 1101..1104 && planning.passEstimator != null)
            optimizer.bestFormation(state.ownedCharacterIds.mapNotNull(profiles::get)
                .sortedByDescending { individualPriority(it, teamContext.targetCount) }.take(EVENT_OWNED_ROSTER_LIMIT), teamContext)
            else null
        val options = tree.getValue(id).filter { option -> option.choiceId in legalByOptionId }.map { option ->
            if (id !in 1101..1104) option else {
                val pool = profiles.values.filter { it.roleClass == ROLE_CLASS_BY_CHOICE[option.choiceId] }
                    .distinctBy { canonicalLabyrinthRoleId(it.characterId) }
                // At most six roles in each swap search. Evaluate the expensive route only for
                // the top candidates, preserving duplicate and collection-only draw weights.
                val ranked = pool.map { role ->
                    val marginal = if (lead == null || canonicalLabyrinthRoleId(role.characterId) in state.ownedCharacterIds) 0.0
                        else optimizer.bestFormation(lead.members + role, teamContext, role.characterId)
                            ?.let { (it.score - lead.score).coerceAtLeast(0.0) } ?: 0.0
                    role to marginal
                }.sortedWith(compareByDescending<Pair<LabyrinthRoleProfile, Double>> { it.second }
                    .thenByDescending { individualPriority(it.first, teamContext.targetCount) }.thenBy { it.first.characterId })
                    .map { canonicalLabyrinthRoleId(it.first.characterId) }
                val k = if (planning.passEstimator != null) GUILD_KEY_ROLES else 0
                option.copy(branches = guildPairBranches(ranked, state.ownedCharacterIds, k, option.branches.single().goldDelta))
            }
        }
        val distinctOptions = options.distinctBy { it.conditionValue to it.branches }
        if (distinctOptions.size == 1) {
            return select(
                legalByOptionId.getValue(distinctOptions.single().choiceId),
                0.0,
                "各选项收益完全相同，直接选择第一项",
                pathBSource(false),
                false,
            )
        }
        val stateLimit = minOf(planning.maxPlanningStates, EVENT_CONTINUATION_MAX_STATES)
        lateinit var budget: PlanningBudget
        val started = System.nanoTime()
        val timedCheck: () -> Unit = {
            checkpoint?.invoke()
            val elapsedNanos = System.nanoTime() - started
            if (elapsedNanos > EVENT_CONTINUATION_TIMEOUT_MILLIS * 1_000_000L) {
                val elapsedMillis = (elapsedNanos + 999_999L) / 1_000_000L
                budget.exceeded(elapsedMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    EVENT_CONTINUATION_TIMEOUT_MILLIS.toInt(), resource = "耗时(ms)")
            }
        }
        val boundedState = state.copy(checkCancelled = timedCheck)
        budget = PlanningBudget(stateLimit, timedCheck)
        var degraded: String? = null
        val best = try {
            val continuation = officialEventContinuation(planning, boundedState, budget)
            val wallet = if (continuation == null) planning.walletCurve(budget) else null
            evaluateEventOptions(boundedState, distinctOptions, eventTree = tree, settings = planning.scoreSettings,
                shopDistributionFn = wallet?.let { it::payouts }, lambdaRate = 0.0, continuation = continuation,
                exams = if (continuation == null) planning.selectedExams else emptyList(), estimator = planning.passEstimator).first()
        } catch (limit: OfficialRouteSolverBudgetExceededException) {
            degraded = limit.degradation("事件$id")
            val unitPts = unitDeltaPts(planning.scoreSettings, state.difficulty)
            evaluateEventOptions(state, distinctOptions, eventTree = tree, settings = planning.scoreSettings,
                targetScore = 0, shopCurve = { s ->
                    if (s.remainingShops == 0) 0.0 else (s.alphaRupee ?: 0) * unitPts.toDouble() / s.discount.price(1200)
                }).first()
        }
        val source = pathBSource(best.usedModel || eventModel)
        return select(legalByOptionId.getValue(best.choiceId), best.totalScore,
            degraded?.let { "$it，按当前选项收益选择" } ?: "按官方分数与后续收益选择",
            degraded?.let { "$source·$it" } ?: source, true)
    }

    /** A duplicate id/slot is ambiguous even if one duplicate happens to have the right name. */
    private fun currentVisual(
        observation: LabyrinthEventChoiceObservation,
        choice: EventChoiceResource,
    ): LabyrinthEventChoiceVisual? {
        val catalogChoice = observation.event.choices.singleOrNull { it.id == choice.id } ?: return null
        if (catalogChoice.slot != choice.slot || catalogChoice.name != choice.name ||
            observation.event.choices.count { it.slot == choice.slot } != 1) return null
        val visual = observation.choices.singleOrNull { it.choice.id == choice.id } ?: return null
        if (observation.choices.count { it.choice.slot == choice.slot } != 1) return null
        return visual.takeIf { it.choice.slot == choice.slot && it.choice.name == choice.name }
    }

    private fun fixedGuildChoiceFor(eventId: String): Triple<String, Int, String>? = when (eventId) {
        "1101" -> Triple("11012", 2, "想要治疗型 成为伙伴！")
        "1102" -> Triple("11021", 1, "想要强化型 成为伙伴！")
        "1103" -> Triple("11031", 1, "想要减益型 成为伙伴！")
        "1104" -> Triple("11042", 2, "想要破防型 成为伙伴！")
        else -> null
    }

    /** Cooking stages two and three are fixed to their catalog default left branch. */
    private fun fixedCookingStageChoiceFor(eventId: String): Triple<String, Int, String>? = when (eventId) {
        "2315" -> Triple("23152", 1, "这样应该就 足够了吧？")
        "3315" -> Triple("33152", 1, "这么多 根本吃不完吧！")
        else -> null
    }

    private fun optionUtility(
        choiceId: Int?,
        evaluation: EvaluationContext,
        visiting: MutableSet<Int>,
        fallback: () -> Utility = { Utility(0.0, "未收录的后续选项") },
    ): Utility {
        choiceId ?: return fallback()
        ROLE_CLASS_BY_CHOICE[choiceId]?.let { roleClass ->
            val pool = rolePool(roleClass, evaluation)
            return Utility(
                pool.average * 2 + coinUtility(200, evaluation),
                "$roleClass 未获得角色${pool.values.size}人；随机×2平均边际${"%.2f".format(pool.average * 2)}；α币200",
            )
        }
        BATTLE_REWARDS[choiceId]?.let { (normal, reward) ->
            val planning = evaluation.planning
            if (planning != null) {
                val effects = EnhancementEffects(planning.enhanceNodeIds, planning.observedRelicIds)
                val adjustedPrize = if (effects.hasRelic40009) reward * 7 / 10 else reward
                val kind = if (normal) LabyrinthCombatKind.NORMAL else LabyrinthCombatKind.EX
                val totalCoins = BattleIncomeRules.goldOnWin(
                    kind, 1, BattleIncomeRules.DEFAULT_WIN_REMAINING_SEC, false, effects,
                    BattleEncounterOrigin.EVENT, adjustedPrize,
                ) ?: adjustedPrize
                val dropPts = unitDeltaPts(planning.scoreSettings, planning.difficulty).toDouble() +
                    if (normal) 0.0 else relicDeltaPts(planning.scoreSettings, planning.difficulty).toDouble()
                return Utility(
                    coinUtility(totalCoins, evaluation) + dropPts,
                    "${if (normal) "普通" else "极难"}斗技场（按过关估算：掉落${dropPts.toInt()}分＋预计α币$totalCoins）",
                )
            }
            val rate = (if (normal) strategy.normalWinRate else strategy.extremeWinRate) / 100.0
            return Utility(
                coinUtility(reward, evaluation) * rate,
                "${if (normal) "普通" else "极难"}战斗奖励α币$reward；按${(rate * 100).toInt()}%胜率估值",
            )
        }
        val coins = { value: Int -> coinUtility(value, evaluation) }
        return when (choiceId) {
            11073 -> Utility(coins(1750), "50%×1500＋50%×2000，期望α币1750")
            11072 -> Utility(
                0.5 * randomClassSelectableRoleUtility(1, evaluation) +
                    0.5 * allSelectableRoleUtility(1, evaluation),
                "50%随机职阶自选1＋50%全角色自选1",
            )
            11071 -> Utility(
                0.5 * randomRelicUtility(2, evaluation) +
                    0.5 * randomRelicUtility(3, evaluation),
                "50%★2遗物＋50%★3遗物",
            )
            11082 -> Utility(coins(1000), "固定α币1000")
            11081 -> Utility(
                0.5 * randomRelicUtility(1, evaluation) +
                    0.5 * randomClassRandomRoleUtility(2, evaluation),
                "50%★1遗物＋50%随机职阶随机角色×2",
            )
            11101, 11102, 11103 -> Utility(coins((5000.0 / 3).toInt()), "猜拳三项奖励结构相同，固定按第一项消除随机点击")
            11111 -> Utility(coins(2000), "固定α币2000")
            11112 -> Utility(
                (randomRelicUtility(1, evaluation) +
                    randomRelicUtility(2, evaluation) +
                    randomRelicUtility(3, evaluation)) / 3,
                "★1～3随机遗物按三档等权估值",
            )
            11121 -> Utility(coins(2000), "固定α币2000")
            11122 -> Utility(
                specificRoleUtility("纯", evaluation) + allRandomRoleUtility(3, evaluation),
                "纯加入＋全角色随机×2～4，按期望3人",
            )
            13141 -> Utility(
                0.5 * (randomRelicUtility(1, evaluation) + continuation(2314, evaluation, visiting)) +
                    0.5 * coins(CHAIN_FAILURE_COIN),
                "钓鱼第1段：50%★1遗物并继续；失败500α币",
            )
            23141 -> Utility(
                0.25 * (randomRelicUtility(2, evaluation) + continuation(3314, evaluation, visiting)) +
                    0.75 * coins(CHAIN_FAILURE_COIN),
                "钓鱼第2段：25%★2遗物并继续；失败500α币",
            )
            33141 -> Utility(
                0.10 * randomRelicUtility(3, evaluation) + 0.90 * coins(CHAIN_FAILURE_COIN),
                "钓鱼第3段：10%★3遗物；失败500α币",
            )
            13151 -> Utility(
                0.5 * continuation(2315, evaluation, visiting) + 0.5 * coins(CHAIN_FAILURE_COIN),
                "料理第1段：50%继续；失败500α币",
            )
            23152 -> Utility(randomClassRandomRoleUtility(2, evaluation), "结束料理并获得随机职阶随机角色×2")
            23151 -> Utility(
                0.5 * continuation(3315, evaluation, visiting) + 0.5 * coins(CHAIN_FAILURE_COIN),
                "继续料理：50%进入第3段；失败500α币",
            )
            33152 -> Utility(randomClassSelectableRoleUtility(2, evaluation), "随机职阶角色自选×2")
            33151 -> Utility(
                0.5 * allSelectableRoleUtility(2, evaluation) + 0.5 * coins(CHAIN_FAILURE_COIN),
                "50%全角色自选×2；失败500α币",
            )
            13161 -> Utility(
                0.5 * (coins(2000) + continuation(2316, evaluation, visiting)) +
                    0.5 * coins(CHAIN_FAILURE_COIN),
                "老虎机第1段：50%α币2000并继续；失败500α币",
            )
            23162, 33162 -> Utility(0.0, "结束挑战，保留已有收益")
            23161 -> Utility(
                0.5 * (coins(4000) + continuation(3316, evaluation, visiting)) +
                    0.5 * coins(CHAIN_FAILURE_COIN),
                "老虎机第2段：50%α币4000并继续；失败500α币",
            )
            33161 -> Utility(0.5 * coins(8000) + 0.5 * coins(CHAIN_FAILURE_COIN), "老虎机第3段：50%α币8000；失败500α币")
            else -> fallback()
        }
    }

    private fun parsedUtility(effects: List<GameEventEffectPrimitive>, evaluation: EvaluationContext): Utility {
        val battle = effects.filterIsInstance<GameEventEffectPrimitive.BattleChallenge>().firstOrNull()
        val (winRate, battlePoints) = battle?.let { challengeUtility(it.extreme, evaluation) } ?: (1.0 to 0.0)
        val value = effects.sumOf { effect ->
            val reward = when (effect) {
                is GameEventEffectPrimitive.AlphaCoin -> coinUtility(effect.amount, evaluation) * winRate
                is GameEventEffectPrimitive.CostCondition -> coinUtility(-(effect.amount ?: 0), evaluation)
                is GameEventEffectPrimitive.Relic -> (1..3).filter { it in effect.minStars..effect.maxStars }
                    .map { randomRelicUtility(it, evaluation) }.averageOrZero() * effect.count
                is GameEventEffectPrimitive.RoleImprint -> {
                    fun marginal(count: Int) = when (effect.scope) {
                        RoleImprintScope.SPECIFIC_ROLE -> specificRoleUtility(effect.name, evaluation)
                        RoleImprintScope.ALL_RANDOM -> allRandomRoleUtility(count, evaluation)
                        RoleImprintScope.ALL_SELECTABLE -> allSelectableRoleUtility(count, evaluation)
                        RoleImprintScope.RANDOM_CLASS_RANDOM -> randomClassRandomRoleUtility(count, evaluation)
                        RoleImprintScope.RANDOM_CLASS_SELECTABLE -> randomClassSelectableRoleUtility(count, evaluation)
                        RoleImprintScope.NAMED_CLASS_RANDOM -> rolePool(ROLE_NAMES[effect.name] ?: effect.name, evaluation).average * count
                    }
                    (marginal(effect.count) + marginal(effect.maxCount)) / 2.0
                }
                is GameEventEffectPrimitive.BattleChallenge -> if (effect == battle) battlePoints else 0.0
                else -> 0.0
            }
            reward * effect.probability
        }
        return Utility(value, effects.joinToString())
    }

    private fun continuation(
        eventId: Int,
        evaluation: EvaluationContext,
        visiting: MutableSet<Int>,
    ): Double {
        if (!visiting.add(eventId)) return 0.0
        val best = CONTINUATION_CHOICES[eventId].orEmpty()
            .maxOfOrNull { optionUtility(it, evaluation, visiting).value }
            ?: 0.0
        visiting.remove(eventId)
        return best
    }

    private fun rolePool(roleClass: String, evaluation: EvaluationContext): RolePool {
        return evaluation.rolePools.getOrPut(roleClass) {
            val values = profiles.values.asSequence()
                .filter { it.roleClass == roleClass && it.characterId !in evaluation.acquiredIds }
                .filter { evaluation.planning != null || it.isStrictDecisionReady }
                .map { candidate -> evaluation.officialUnitPoints ?: candidateMarginal(candidate, evaluation) }
                .sortedDescending()
                .toList()
            RolePool(values, values.averageOrZero())
        }
    }

    private fun allRoleValues(evaluation: EvaluationContext): List<Double> =
        evaluation.allRoleValues ?: profiles.values.asSequence()
            .filter { it.roleClass in ROLE_CLASSES && it.characterId !in evaluation.acquiredIds }
            .filter { evaluation.planning != null || it.isStrictDecisionReady }
            .map { candidate -> evaluation.officialUnitPoints ?: candidateMarginal(candidate, evaluation) }
            .sortedDescending()
            .toList()
            .also { evaluation.allRoleValues = it }

    private fun acquiredProfiles(evaluation: EvaluationContext): List<LabyrinthRoleProfile> =
        evaluation.acquiredProfiles ?: evaluation.acquiredIds.mapNotNull(profiles::get)
            .sortedByDescending { individualPriority(it, evaluation.context.targetCount) }
            .take(EVENT_OWNED_ROSTER_LIMIT)
            .also { evaluation.acquiredProfiles = it }

    /**
     * Reuses only values that are provably identical inside one pure evaluation. The baseline
     * formation is the same for every candidate, and a candidate has the same marginal whether it
     * is reached through its role-class pool or the all-role pool. Neither cache stores screen
     * evidence, button state or action permission; callers still revalidate every live decision.
     */
    private fun candidateMarginal(
        candidate: LabyrinthRoleProfile,
        evaluation: EvaluationContext,
    ): Double {
        evaluation.candidateMarginals[candidate]?.let { return it }
        val owned = acquiredProfiles(evaluation)
        val baselineScore = if (evaluation.baselineScoreComputed) {
            evaluation.baselineScore ?: 0.0
        } else {
            val computed = optimizer.bestFormation(owned, evaluation.context)?.score
            evaluation.baselineScore = computed
            evaluation.baselineScoreComputed = true
            computed ?: 0.0
        }
        val pool = (owned + candidate).distinctBy(LabyrinthRoleProfile::characterId)
        val first = optimizer.bestFormation(pool, evaluation.context)
        val forced = optimizer.bestFormation(pool, evaluation.context, candidate.characterId)
        val marginal = max(
            0.0,
            (first?.score ?: 0.0) + (forced?.score ?: 0.0) * 0.35 - baselineScore * 1.35,
        )
        evaluation.candidateMarginals[candidate] = marginal
        return marginal
    }

    private fun individualPriority(role: LabyrinthRoleProfile, targetCount: Int): Double {
        val physical = when (targetCount.coerceAtMost(3)) {
            1 -> role.physicalDamage1Target
            2 -> role.physicalDamage2Target
            else -> role.physicalDamage3Target
        } ?: role.physicalDamagePotential
        val magic = when (targetCount.coerceAtMost(3)) {
            1 -> role.magicDamage1Target
            2 -> role.magicDamage2Target
            else -> role.magicDamage3Target
        } ?: role.magicDamagePotential
        return role.effectiveUserScore.orZero() + physical.orZero() + magic.orZero() +
            role.functions.reliableVanguard.orZero() * 0.5 +
            role.functions.physicalDefenseDown.orZero() * 0.3 +
            role.functions.magicDefenseDown.orZero() * 0.3
    }

    private fun randomClassRandomRoleUtility(count: Int, evaluation: EvaluationContext): Double {
        val pools = ROLE_CLASSES.map { rolePool(it, evaluation) }.filter { it.values.isNotEmpty() }
        return pools.map { it.average * count }.averageOrZero()
    }

    private fun randomClassSelectableRoleUtility(count: Int, evaluation: EvaluationContext): Double {
        val pools = ROLE_CLASSES.map { rolePool(it, evaluation) }.filter { it.values.isNotEmpty() }
        return pools.map { it.values.take(count).sum() }.averageOrZero()
    }

    private fun allRandomRoleUtility(count: Int, evaluation: EvaluationContext): Double =
        allRoleValues(evaluation).averageOrZero() * count

    private fun allSelectableRoleUtility(count: Int, evaluation: EvaluationContext): Double =
        allRoleValues(evaluation).take(count).sum()

    private fun specificRoleUtility(name: String, evaluation: EvaluationContext): Double {
        val role = profiles.values.firstOrNull { it.displayName == name } ?: return 0.0
        if (role.characterId in evaluation.acquiredIds) return 0.0
        evaluation.planning?.let { planning ->
            if (evaluation.localOnly) return requireNotNull(evaluation.officialUnitPoints)
            val result = evaluation.specificRoles.getOrPut(role.characterId) {
                tryPathB {
                    evaluateRoleChoices(planning.planningState(evaluation.acquiredIds), listOf(role.characterId),
                        planning.selectedExams, planning.passEstimator, planning.scoreSettings,
                        shopCurve = evaluation.wallet!!::value).single()
                }
            }
            if (result != null) {
                evaluation.usedModel = evaluation.usedModel || result.usedModel
                return result.totalScore
            }
            return requireNotNull(evaluation.officialUnitPoints)
        }
        return candidateMarginal(role, evaluation)
    }

    private fun randomRelicUtility(rarity: Int, evaluation: EvaluationContext): Double =
        evaluation.planning?.let { relicDeltaPts(it.scoreSettings, it.difficulty).toDouble() }
            ?: LabyrinthRelicMark.entries.map { relicMarkUtility(it, rarity.coerceIn(1, 3), evaluation.relicStacks) }.average()

    private fun bestRelicUtility(rarity: Int, stacks: Map<LabyrinthRelicMark, Int>): Double =
        LabyrinthRelicMark.entries.maxOf { relicMarkUtility(it, rarity, stacks) }

    private fun coinUtility(coins: Int, evaluation: EvaluationContext): Double {
        val planning = evaluation.planning
            ?: return coins / 1800.0 * max(2.5, bestRelicUtility(1, evaluation.relicStacks))
        if (evaluation.localOnly) return if (planning.remainingShops == 0) 0.0 else
            coins * requireNotNull(evaluation.officialUnitPoints) / planning.planningState(evaluation.acquiredIds).discount.price(1200)
        return evaluation.coins.getOrPut(coins) {
            // With no observed wallet, value the amount on its own as a reference payout.
            val wallet = planning.alphaRupee
            val before = wallet ?: 0
            val delta = if (wallet == null) kotlin.math.abs(coins) else coins.coerceAtLeast(-wallet)
            val state = planning.planningState(evaluation.acquiredIds)
            val curve = requireNotNull(evaluation.wallet)
            val points = curve.value(state.copy(alphaRupee = before + delta)) - curve.value(state.copy(alphaRupee = before))
            if (wallet == null && coins < 0) -points else points
        }
    }

    private fun challengeUtility(extreme: Boolean, evaluation: EvaluationContext): Pair<Double, Double> {
        val ruleRate = (if (extreme) strategy.extremeWinRate else strategy.normalWinRate) / 100.0
        val planning = evaluation.planning ?: return ruleRate to 0.0
        val isArena = evaluation.eventId == LabyrinthArenaEvent.ID ||
            evaluation.eventId?.toIntOrNull() in setOf(1105, 1109, 1113, 1117)
        if (isArena) {
            val dropPts = unitDeltaPts(planning.scoreSettings, planning.difficulty).toDouble() +
                if (extreme) relicDeltaPts(planning.scoreSettings, planning.difficulty).toDouble() else 0.0
            return 1.0 to dropPts
        }
        val normal = normalWinDeltaPts(planning.scoreSettings, planning.difficulty)
        val reward = if (extreme) exWinDeltaPts(planning.scoreSettings, planning.difficulty) else normal
        val exam = planning.eventExam?.takeIf { it.origin == BattleEncounterOrigin.EVENT &&
            it.eventInstance == evaluation.eventId && !it.isBoss && it.isEx == extreme && it.area == planning.currentArea }
        val estimator = planning.passEstimator
        if (!evaluation.localOnly && exam != null && estimator != null && normal > 0) {
            val state = planning.planningState(evaluation.acquiredIds)
            val estimate = tryPathB { estimator.estimate(state, exam) }
            if (estimate != null && estimate.pPass in 0.0..1.0) {
                val value = battleValue(state, listOf(exam),
                    { _, _ -> estimate }, planning.scoreSettings)
                evaluation.usedModel = true
                return estimate.pPass to value
            }
        }
        return ruleRate to (reward * ruleRate)
    }

    private fun relicMarkUtility(
        mark: LabyrinthRelicMark,
        amount: Int,
        stacks: Map<LabyrinthRelicMark, Int>,
    ): Double {
        var value = 0.0
        var current = stacks[mark].orZero()
        val baseline = setOf(LabyrinthRelicMark.ACCELERATION, LabyrinthRelicMark.CRITICAL, LabyrinthRelicMark.DEFENSE)
        val baselineComplete = baseline.all { stacks[it].orZero() >= 4 }
        repeat(amount) {
            val next = current + 1
            value += when {
                !baselineComplete && mark in baseline && current < 4 -> 8.0
                !baselineComplete -> 2.5
                else -> {
                    val unfinished = LabyrinthRelicMark.entries.filter { stacks[it].orZero() < 15 }
                    val highest = unfinished.maxByOrNull { stacks[it].orZero() }
                    val debuffPivot = stacks[LabyrinthRelicMark.DEBUFF].orZero() >= 12 &&
                        (highest == null || stacks[LabyrinthRelicMark.DEBUFF].orZero() + 2 >= stacks[highest].orZero())
                    val focus = if (debuffPivot) LabyrinthRelicMark.DEBUFF else highest
                    if (mark == focus) 6.0 else 3.0
                }
            }
            if (current < 15 && next >= 15) {
                value += if (mark == LabyrinthRelicMark.DEBUFF) 16.0 else 10.0
            }
            current = next
        }
        return value
    }

    private data class EvaluationContext(
        val acquiredIds: Set<String>,
        val context: LabyrinthRoleDecisionContext,
        val relicStacks: Map<LabyrinthRelicMark, Int>,
        val planning: LabyrinthRunPlanningContext?,
        val eventId: String? = null,
        val localOnly: Boolean = false,
        val rolePools: MutableMap<String, RolePool> = mutableMapOf(),
        var acquiredProfiles: List<LabyrinthRoleProfile>? = null,
        var allRoleValues: List<Double>? = null,
        val candidateMarginals: MutableMap<LabyrinthRoleProfile, Double> = mutableMapOf(),
        var baselineScore: Double? = null,
        var baselineScoreComputed: Boolean = false,
    ) {
        val wallet by lazy { planning?.walletCurve() }
        val officialUnitPoints = planning?.let { unitDeltaPts(it.scoreSettings, it.difficulty).toDouble() }
        val coins = mutableMapOf<Int, Double>()
        val specificRoles = mutableMapOf<String, com.landosol.toolbox.labyrinth.kernel.planning.RoleChoiceEval?>()
        var usedModel = false
    }

    private data class RolePool(val values: List<Double>, val average: Double)
    private data class Utility(val value: Double, val detail: String)
    private data class EvaluatedChoice(
        val choice: EventChoiceResource, val utility: Double, val detail: String, val planningSource: String?,
    )

    private companion object {
        val ROLE_NAMES = mapOf("坦克" to "掩护者", "治疗" to "治疗者", "强化" to "增幅者", "增益" to "增益者",
            "减益" to "减益者", "干扰" to "妨碍者", "攻击" to "攻击者", "破防" to "破防者")
        val ROLE_CLASS_BY_CHOICE = mapOf(
            11011 to "掩护者", 11012 to "治疗者",
            11021 to "增幅者", 11022 to "增益者",
            11031 to "减益者", 11032 to "妨碍者",
            11041 to "攻击者", 11042 to "破防者",
        )
        val ROLE_CLASSES = ROLE_CLASS_BY_CHOICE.values.distinct()
        val BATTLE_REWARDS = mapOf(
            11051 to (true to 200), 11052 to (false to 300),
            11091 to (true to 300), 11092 to (false to 450),
            11131 to (true to 400), 11132 to (false to 600),
            11171 to (true to 500), 11172 to (false to 750),
        )
        val CONTINUATION_CHOICES = mapOf(
            2314 to listOf(23141), 3314 to listOf(33141),
            2315 to listOf(23152, 23151), 3315 to listOf(33152, 33151),
            2316 to listOf(23162, 23161), 3316 to listOf(33162, 33161),
        )
        const val GUILD_KEY_ROLES = 4
        const val EVENT_CONTINUATION_MAX_STATES = 32_000
        const val EVENT_CONTINUATION_TIMEOUT_MILLIS = 1_500L
        const val CHAIN_FAILURE_COIN = 500
        const val EVENT_OWNED_ROSTER_LIMIT = 12
        const val MINIMUM_BLUE_BUTTON_CONFIDENCE = 0.18
        /**
         * Bright-blue fraction a button must reach to count as usable.
         *
         * Measured: usable buttons score 0.54-0.55 (2026-09-21 stone-slab screenshot and the
         * single-choice fishing fixture), unaffordable ones exactly 0.00. 0.35 sits in the middle
         * of that gap with room for a differently sized button or a compressed screenshot.
         */
        const val MINIMUM_ENABLED_BUTTON_CONFIDENCE = 0.35
        const val MAX_CACHE_ENTRIES = 12
    }
}

private fun Double?.orZero(): Double = this ?: 0.0
private fun Int?.orZero(): Int = this ?: 0
private fun List<Double>.averageOrZero(): Double = if (isEmpty()) 0.0 else average()
