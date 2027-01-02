package com.landosol.toolbox.desktop.app.adapters.storage

import com.landosol.toolbox.desktop.shared.AtomicFiles
import com.landosol.toolbox.core.config.checkJsonStructure
import com.landosol.toolbox.core.logging.LogRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

// Older batch journals also keep nextResumedRunId's suffix, including worker-prefixed IDs.
private val resumedRun = Regex("-resume[0-9]+$")
internal fun isResumedRunId(id: String) = resumedRun.containsMatchIn(id)
private val interruptedResults = setOf("手动停止", "已停止", "异常停止", "结果未确认", "未正常结束", "应用退出")

@Serializable
data class DesktopRunRecord(val id: String, val startedAt: Long, val alias: String, val type: String, val goal: String,
    val endedAt: Long? = null, val result: String = "运行中", val reason: String = "", val cleared: Int = 0, val singleRun: Boolean = false,
    val deviceId: String? = null, val deviceName: String? = null, val accountId: Long? = null,
    val score: Long? = null, val strategy: StrategyIdentity? = null, val startedMidRun: Boolean = false) {
    val durationMillis: Long? get() {
        val end = endedAt ?: return null
        if (singleRun && (startedMidRun || result in interruptedResults || isResumedRunId(id))) return null
        return (end - startedAt).coerceAtLeast(0)
    }
}

internal fun syncScoreInReason(reason: String, score: Long?): String {
    if (score == null || score <= 0L) return reason
    if ("分数未识别" !in reason) return reason
    return reason.replace("分数未识别", "分数$score")
}

/** Event journal. Each UTF-8 line is written under one exclusive writer lock and forced to disk.
 * Compaction only applies the documented retention policy; replacement is atomic. No credentials. */
class RunHistoryStore(directory: Path, private val notice: (String) -> Unit, private val now: () -> Long = System::currentTimeMillis,
    private val limit: Int = 5000,
    private val decorate: (DesktopRunRecord) -> DesktopRunRecord = { it },
    private val onRecord: (DesktopRunRecord) -> Unit = {},
    private val onScoreRecord: (DesktopRunRecord) -> Unit = onRecord) {
    private val file = directory.resolve("runs.jsonl")
    private var needsCompaction = false
    private val mutable = MutableStateFlow(load())
    // Recovery runs asynchronously; only records loaded from the previous process qualify.
    private var interruptedIds = mutable.value.filter { it.endedAt == null }.map { it.id }.toSet()
    val records = mutable.asStateFlow()
    private val pendingScores = linkedMapOf<String, Long>()
    private fun encode(r: DesktopRunRecord) = buildJsonObject {
        put("id", r.id)
        put("startedAt", r.startedAt)
        put("alias", r.alias)
        put("type", r.type)
        put("goal", r.goal)
        put("endedAt", r.endedAt)
        put("result", r.result)
        put("reason", LogRedactor.redact(r.reason))
        put("cleared", r.cleared)
        put("singleRun", r.singleRun)
        if (r.startedMidRun) put("startedMidRun", true)
        put("deviceId", r.deviceId)
        put("deviceName", r.deviceName)
        put("accountId", r.accountId)
        put("score", r.score)
        put("strategy", r.strategy?.let { strategy ->
            buildJsonObject {
                put("id", strategy.id)
                put("name", strategy.name)
                put("revision", strategy.revision)
            }
        } ?: JsonNull)
    }.toString()

    private fun JsonObject.string(key: String): String {
        val value = getValue(key).jsonPrimitive
        require(value.isString) { "Expected a string for $key" }
        return value.content
    }

    private fun decode(line: String): DesktopRunRecord {
        checkJsonStructure(line)
        val json = Json.parseToJsonElement(line).jsonObject
        fun optionalString(key: String): String? =
            if (json[key] == null || json[key] == JsonNull) null else json.string(key)
        fun optionalLong(key: String): Long? = json[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.long
        return DesktopRunRecord(
            id = json.string("id"),
            startedAt = json.getValue("startedAt").jsonPrimitive.long,
            alias = json.string("alias"),
            type = json.string("type"),
            goal = json.string("goal"),
            endedAt = optionalLong("endedAt"),
            result = json.string("result"),
            reason = json["reason"]?.takeUnless { it == JsonNull }?.let {
                if (it is JsonPrimitive) it.content else it.toString()
            }.orEmpty(),
            cleared = (json["cleared"] as? JsonPrimitive)?.intOrNull ?: 0,
            startedMidRun = (json["startedMidRun"] as? JsonPrimitive)?.booleanOrNull ?: false,
            singleRun = (json["singleRun"] as? JsonPrimitive)?.booleanOrNull ?: false,
            deviceId = optionalString("deviceId"),
            deviceName = optionalString("deviceName"),
            accountId = optionalLong("accountId"),
            score = optionalLong("score"),
            strategy = (json["strategy"] as? JsonObject)?.let {
                StrategyIdentity(it.string("id"), it.string("name"), it.getValue("revision").jsonPrimitive.long)
            },
        )
    }
    private fun retained(rows: Collection<DesktopRunRecord>): List<DesktopRunRecord> = rows.filter { it.startedAt >= now()-180L*86_400_000 }
        .sortedBy { it.startedAt }.takeLast(limit)
    private fun load(): List<DesktopRunRecord> {
        if(!Files.exists(file)) return emptyList()
        val rows = linkedMapOf<String,DesktopRunRecord>(); var damaged = 0
        Files.newBufferedReader(file).useLines { lines -> lines.forEach { line ->
            if(line.isNotBlank()) try { decode(line).let { rows[it.id]=it } } catch(_:Exception) { damaged++ }
        } }
        if(damaged>0) notice("运行记录有 $damaged 行损坏，已跳过；其余记录可用。")
        val kept=retained(rows.values)
        needsCompaction=kept.size<rows.size
        return kept
    }
    @Synchronized fun put(record: DesktopRunRecord) {
        write(record, scoreOnly = false)
    }
    private fun write(record: DesktopRunRecord, scoreOnly: Boolean) {
        val value = decorate(record)
        val pendingScore = pendingScores.remove(value.id)
        val score = if (value.singleRun) value.score ?: mutable.value.firstOrNull { it.id == value.id }?.score ?: pendingScore else value.score
        val reason = if (value.singleRun) syncScoreInReason(value.reason, score) else value.reason
        val safe = value.copy(alias=LogRedactor.redact(value.alias),goal=LogRedactor.redact(value.goal),reason=LogRedactor.redact(reason),score=score)
        Files.createDirectories(file.parent)
        // Repair a crash-truncated final line before appending, leaving it as an independently skipped line.
        FileChannel.open(file, CREATE, READ, WRITE).use { channel ->
            val size=channel.size(); var prefix=""
            if(size>0) { val last=ByteBuffer.allocate(1);channel.position(size-1);channel.read(last);if(last.array()[0]!=10.toByte()) prefix="\n" }
            channel.position(channel.size())
            val buffer=ByteBuffer.wrap((prefix+encode(safe)+"\n").toByteArray(Charsets.UTF_8))
            while(buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        val all=mutable.value.filterNot { it.id==safe.id }+safe
        val kept=retained(all)
        mutable.value=kept
        if (scoreOnly) onScoreRecord(safe) else onRecord(safe)
        if(kept.size<all.size || Files.size(file)>8L*1024*1024) compact()
    }

    @Synchronized
    fun scoreFor(id: String): Long? =
        mutable.value.firstOrNull { it.id == id }?.score ?: pendingScores[id]

    /** Late OCR patches exactly one run, including after finish; never changes its terminal outcome. */
    @Synchronized fun supplementScore(id: String, score: Long): Boolean {
        if (score <= 0) return false
        val row = mutable.value.firstOrNull { it.id == id }
        if (row == null) {
            pendingScores[id] = score
            while (pendingScores.size > 16) pendingScores.remove(pendingScores.keys.first())
            return false
        }
        if (!row.singleRun || row.score == score) return false
        write(row.copy(score = score), scoreOnly = true)
        return true
    }
    @Synchronized fun recoverInterrupted() {
        if (needsCompaction) { compact(); needsCompaction = false }
        mutable.value.filter { it.id in interruptedIds && it.endedAt == null }.forEach {
            put(it.copy(endedAt=now(),result="未正常结束",reason="上次进程退出前未记录终态，请检查游戏当前状态。"))
        }
        interruptedIds = emptySet()
    }
    @Synchronized fun compact() { AtomicFiles.write(file,mutable.value.joinToString("\n",postfix=if(mutable.value.isEmpty()) "" else "\n",transform=::encode).toByteArray(Charsets.UTF_8)) }
    @Synchronized fun finish(
        id: String, result: String, reason: String, cleared: Int = 0, score: Long? = null,
        endedAt: Long? = null, startedMidRun: Boolean = false,
    ) {
        val row = mutable.value.firstOrNull { it.id == id && it.endedAt == null } ?: return
        put(row.copy(endedAt = endedAt ?: now(), result = result, reason = reason, cleared = cleared,
            score = score, startedMidRun = row.startedMidRun || startedMidRun))
    }
}
