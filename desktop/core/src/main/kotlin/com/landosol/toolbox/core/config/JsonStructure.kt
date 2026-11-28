package com.landosol.toolbox.core.config

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Rejects excessive nesting and duplicate object keys before tree parsing can discard them. */
fun checkJsonStructure(text: String, maxDepth: Int = Int.MAX_VALUE) {
    data class Frame(val objectFrame: Boolean, val keys: MutableSet<String> = hashSetOf(), var expectingKey: Boolean = true)

    val stack = mutableListOf<Frame>()
    var index = 0
    while (index < text.length) {
        when (text[index]) {
            '{', '[' -> {
                stack += Frame(text[index] == '{')
                if (stack.size > maxDepth) throw SerializationException("配置嵌套层数过多")
            }
            '}', ']' -> {
                if (stack.isEmpty()) throw SerializationException("配置结构损坏")
                stack.removeAt(stack.lastIndex)
            }
            ',' -> stack.lastOrNull()?.let { if (it.objectFrame) it.expectingKey = true }
            '"' -> {
                val start = index++
                while (index < text.length && text[index] != '"') {
                    if (text[index] == '\\') index++
                    index++
                }
                if (index >= text.length) throw SerializationException("配置字符串不完整")
                val frame = stack.lastOrNull()
                if (frame != null && frame.objectFrame && frame.expectingKey) {
                    val key = try {
                        Json.decodeFromString<String>(text.substring(start, index + 1))
                    } catch (failure: SerializationException) {
                        throw SerializationException("配置字段名无效", failure)
                    }
                    if (!frame.keys.add(key)) throw SerializationException("配置包含重复字段，已拒绝导入")
                    frame.expectingKey = false
                }
            }
        }
        index++
    }
    if (stack.isNotEmpty()) throw SerializationException("配置结构不完整")
}
