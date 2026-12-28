package org.limpidd.sos.mobile

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private val stableVersion = Regex("""v?(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")

private fun versionParts(version: String): List<Long>? {
    val match = stableVersion.matchEntire(version) ?: return null
    return match.groupValues.drop(1).map { it.toLongOrNull() ?: return null }
}

private fun fetchRelease(url: String): String {
    val client = OkHttpClient.Builder().followRedirects(false).callTimeout(3, TimeUnit.SECONDS).build()
    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
        check(response.isSuccessful)
        val body = checkNotNull(response.body)
        check(!body.source().request(16_385))
        return body.string()
    }
}

internal fun latestAndroidUpdate(installed: String, get: (String) -> String = ::fetchRelease): String? {
    val current = versionParts(installed) ?: return null
    return try {
        val json = get("https://limpidd.com/api/releases/latest")
        val version = Json.parseToJsonElement(json).jsonObject["version"]?.jsonPrimitive ?: return null
        if (!version.isString) return null
        val latest = versionParts(version.content) ?: return null
        val firstChange = latest.indices.firstOrNull { latest[it] != current[it] } ?: return null
        version.content.removePrefix("v").takeIf { latest[firstChange] > current[firstChange] }
    } catch (_: Exception) {
        null
    }
}
