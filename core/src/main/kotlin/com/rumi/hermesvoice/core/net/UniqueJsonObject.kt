package com.rumi.hermesvoice.core.net

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

private val jsonToken = Regex(
    """[ \t\r\n]*+("(?:[^"\\\x00-\x1f]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|""" +
        """(?:-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null)""" +
        """(?=[ \t\r\n,\]\}]|$)|[\{\}\[\],:])""",
)

/** Check the original field names because Android's JSONTokener keeps only the last duplicate. */
internal fun uniqueJsonObject(body: String): JSONObject? {
    if (body.firstOrNull { it !in " \t\r\n" } != '{') return null
    return try {
        val containers = ArrayDeque<MutableSet<String>?>()
        var previousString: String? = null
        var offset = 0
        while (offset < body.length) {
            val match = jsonToken.matchAt(body, offset)
            if (match == null) {
                if (body.substring(offset).all { it in " \t\r\n" }) break
                return null
            }
            val token = match.groupValues[1]
            when (token[0]) {
                '{' -> containers.addLast(mutableSetOf())
                '[' -> containers.addLast(null)
                '}' -> if (containers.removeLastOrNull() == null) return null
                ']' -> if (containers.isEmpty() || containers.removeLast() != null) return null
                ':' -> {
                    val keys = containers.lastOrNull() ?: return null
                    val name = previousString ?: return null
                    if (!keys.add(JSONTokener(name).nextValue() as String)) return null
                }
            }
            previousString = token.takeIf { it[0] == '"' }
            offset = match.range.last + 1
        }
        if (containers.isNotEmpty()) return null

        val reader = JSONTokener(body)
        val json = reader.nextValue() as? JSONObject ?: return null
        json.takeIf { reader.nextClean() == '\u0000' }
    } catch (_: JSONException) { null }
}
