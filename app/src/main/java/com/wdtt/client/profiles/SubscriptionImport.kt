package com.wdtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class ParsedRemoteSubscription(
    val profiles: List<ConnectionProfile>,
    val subscriptionName: String? = null,
    val description: String = "",
    val trafficUsedMb: Double = 0.0,
    val trafficLimitMb: Double = 0.0,
    val updatedAt: String = "",
    val version: Int = 0
)

object SubscriptionImport {
    private val configLinkPrefix = Regex("^(qwdtt|27white):(?://)?config(?=[?#]|$)", RegexOption.IGNORE_CASE)
    private val subDeepLinkPrefix = Regex("^(qwdtt|27white):(?://)?(sub|add)(?=[/?#]|$)", RegexOption.IGNORE_CASE)

    internal fun isConfigLink(text: String): Boolean = configLinkPrefix.containsMatchIn(text)

    internal fun isSubscriptionDeepLink(text: String): Boolean =
        subDeepLinkPrefix.containsMatchIn(text.trim().removePrefix("\uFEFF"))

    internal fun extractSubscriptionUrl(rawText: String): String? {
        val trimmed = rawText.trim().removePrefix("\uFEFF")
        val match = subDeepLinkPrefix.find(trimmed) ?: return null
        val action = match.groupValues[2].lowercase()
        val withoutFragment = trimmed.substring(match.range.last + 1).substringBefore('#')
        val candidate = if (action == "add") {
            val afterSlash = withoutFragment.removePrefix("/")
            if (afterSlash.startsWith("?")) parseQueryParam(afterSlash.substring(1), "url", "sub")
            else percentDecode(afterSlash)
        } else {
            val query = withoutFragment.substringAfter('?', "")
            parseQueryParam(query, "url", "sub")
        }?.trim().orEmpty()
        require(
            candidate.startsWith("http://", ignoreCase = true) ||
                candidate.startsWith("https://", ignoreCase = true)
        ) { "Некорректная ссылка подписки" }
        return candidate
    }

    private fun parseQueryParam(query: String, vararg names: String): String? {
        if (query.isBlank()) return null
        for (part in query.split('&')) {
            val eqIdx = part.indexOf('=')
            val key = percentDecode(if (eqIdx >= 0) part.substring(0, eqIdx) else part).trim().lowercase()
            if (key in names) {
                val value = if (eqIdx >= 0) part.substring(eqIdx + 1) else ""
                return percentDecode(value)
            }
        }
        return null
    }

    private fun percentDecode(input: String): String {
        if ('%' !in input) return input
        val out = java.io.ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val hex = input.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.write(hex)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes)
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }

    suspend fun fetch(url: String): Result<ParsedRemoteSubscription> = withContext(Dispatchers.IO) {
        try {
            val trimmed = url.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
                return@withContext Result.failure(IllegalArgumentException("Адрес подписки должен начинаться с http:// или https://"))
            }
            val conn = (URL(trimmed).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 20_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("User-Agent", "qWDTT-Subscription/1.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return@withContext Result.failure(IllegalStateException("HTTP $code"))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            val parsed = parsePayload(body)
                ?: return@withContext Result.failure(IllegalArgumentException("Неверный формат подписки"))
            if (parsed.profiles.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("В подписке нет профилей"))
            }
            Result.success(parsed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parsePayload(rawText: String): ParsedRemoteSubscription? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null

        var jsonStr = trimmed
        if (!trimmed.startsWith("[") && !trimmed.startsWith("{") && !isConfigLink(trimmed)) {
            try {
                val decoded = android.util.Base64.decode(trimmed, android.util.Base64.DEFAULT)
                jsonStr = String(decoded, Charsets.UTF_8).trim()
            } catch (_: Exception) {
            }
        }

        if (isConfigLink(jsonStr)) {
            val single = parseConfigLink(jsonStr) ?: return null
            return ParsedRemoteSubscription(profiles = listOf(single), subscriptionName = single.name)
        }

        var description = ""
        var trafficUsed = 0.0
        var trafficLimit = 0.0
        var updatedAt = ""
        var version = 0
        var suggestedName: String? = null

        if (jsonStr.startsWith("{")) {
            try {
                val root = JSONObject(jsonStr)
                suggestedName = root.optString("subscriptionName", root.optString("groupName", "")).ifBlank { null }
                description = root.optString("description", root.optString("info", ""))
                trafficUsed = root.optDouble("trafficUsedMb", root.optDouble("trafficMb", 0.0))
                trafficLimit = root.optDouble("trafficLimitMb", root.optDouble("trafficLimit", 0.0))
                updatedAt = root.optString("updatedAt", root.optString("updated", ""))
                version = root.optInt("version", 0)

                val array = root.optJSONArray("profiles") ?: root.optJSONArray("servers")
                if (array != null) {
                    val profiles = parseProfileArray(array, suggestedName)
                    if (profiles.isNotEmpty()) {
                        return ParsedRemoteSubscription(
                            profiles = profiles,
                            subscriptionName = suggestedName,
                            description = description,
                            trafficUsedMb = trafficUsed,
                            trafficLimitMb = trafficLimit,
                            updatedAt = updatedAt,
                            version = version
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (jsonStr.startsWith("[")) {
            try {
                val array = JSONArray(jsonStr)
                if (array.length() > 0) {
                    val first = array.optJSONObject(0)
                    val gName = first?.optString("groupName", "") ?: ""
                    if (gName.isNotBlank()) suggestedName = gName
                }
                val profiles = parseProfileArray(array, suggestedName)
                if (profiles.isNotEmpty()) {
                    return ParsedRemoteSubscription(
                        profiles = profiles,
                        subscriptionName = suggestedName,
                        description = description,
                        trafficUsedMb = trafficUsed,
                        trafficLimitMb = trafficLimit,
                        updatedAt = updatedAt,
                        version = version
                    )
                }
            } catch (_: Exception) {
            }
        }

        return null
    }

    private fun parseProfileArray(array: JSONArray, fallbackGroupName: String?): List<ConnectionProfile> {
        val list = mutableListOf<ConnectionProfile>()
        for (i in 0 until array.length()) {
            val jsonObj = array.optJSONObject(i) ?: continue
            parseProfileObject(jsonObj)?.let { list.add(it) }
        }
        return list
    }

    internal fun normalizeCountryFlag(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length == 2 && trimmed.all { it in 'a'..'z' || it in 'A'..'Z' }) {
            return trimmed.uppercase()
        }
        val cps = trimmed.codePoints().toArray()
        if (cps.size == 2 && cps.all { it in 0x1F1E6..0x1F1FF }) {
            val first = ('A'.code + (cps[0] - 0x1F1E6)).toChar()
            val second = ('A'.code + (cps[1] - 0x1F1E6)).toChar()
            return "$first$second"
        }
        return ""
    }

    private fun parseProfileObject(jsonObj: JSONObject): ConnectionProfile? {
        val name = jsonObj.optString("name", "Imported")
        val peer = jsonObj.optString("peer", "")
        if (peer.isBlank()) return null
        val hashes = jsonObj.optString("hashes", jsonObj.optString("vkHashes", ""))
        val workers = jsonObj.optInt("workers", jsonObj.optInt("workersPerHash", 9))
        val port = jsonObj.optInt("port", jsonObj.optInt("listenPort", 9000))
        val pass = jsonObj.optString("password", jsonObj.optString("pass", ""))
        val traffic = jsonObj.optDouble("trafficMb", jsonObj.optDouble("trafficUsedMb", 0.0))
        val flagRaw = jsonObj.optString("flag").ifBlank { jsonObj.optString("countryFlag") }
        return ConnectionProfile(
            id = UUID.randomUUID().toString(),
            name = name,
            peer = peer,
            vkHashes = hashes,
            workersPerHash = workers,
            listenPort = port,
            password = pass,
            trafficMb = traffic.coerceAtLeast(0.0),
            groupId = "",
            useGlobalHashes = hashes.isBlank(),
            countryFlag = normalizeCountryFlag(flagRaw),
        )
    }

    internal fun parseConfigLink(trimmed: String, defaultWorkers: Int = 9): ConnectionProfile? {
        val prefix = configLinkPrefix.find(trimmed) ?: return null
        return try {
            val uri = android.net.Uri.parse("qwdtt://config" + trimmed.substring(prefix.range.last + 1))
            val name = uri.getQueryParameter("name") ?: "QR Профиль"
            val peerRaw = uri.getQueryParameter("peer")?.takeIf { it.isNotBlank() } ?: return null
            val portHint = uri.getQueryParameter("dtls_port") ?: uri.getQueryParameter("server_port")
            val peer = if (portHint != null) {
                PeerAddress.ensurePort(peerRaw, portHint.toIntOrNull()?.coerceIn(1, 65535) ?: 56000)
            } else peerRaw
            val hashes = uri.getQueryParameter("hashes") ?: ""
            val workers = uri.getQueryParameter("workers")?.toIntOrNull() ?: defaultWorkers
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 9000
            val pass = uri.getQueryParameter("pass") ?: uri.getQueryParameter("password") ?: ""
            val flagRaw = uri.getQueryParameter("flag") ?: uri.getQueryParameter("countryFlag")
            ConnectionProfile(
                id = UUID.randomUUID().toString(),
                name = name,
                peer = peer,
                vkHashes = hashes,
                workersPerHash = workers,
                listenPort = port,
                password = pass,
                useGlobalHashes = hashes.isBlank(),
                countryFlag = normalizeCountryFlag(flagRaw),
            )
        } catch (_: Exception) {
            null
        }
    }
}
