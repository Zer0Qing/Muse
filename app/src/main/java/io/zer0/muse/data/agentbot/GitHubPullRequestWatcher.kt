package io.zer0.muse.data.agentbot

import java.io.IOException
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Public PR metadata only. No credentials, scripts, arbitrary URLs, or PR-authored text. */
internal object GitHubPullRequestWatcher {
    const val KIND = "github_pr"
    const val MIN_INTERVAL_MINUTES = 15

    private val prUrl = Regex(
        """https://github\.com/([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9_.-]{1,100})/pull/([1-9][0-9]{0,9})/?""",
        RegexOption.IGNORE_CASE,
    )
    private val sha = Regex("[0-9a-f]{40,64}")
    private val counts = Regex("0|[1-9][0-9]{0,9}")

    data class Target(val owner: String, val repo: String, val number: Int) {
        val webUrl: String get() = "https://github.com/$owner/$repo/pull/$number"
        val apiUrl: String get() = "https://api.github.com/repos/$owner/$repo/pulls/$number"
        val label: String get() = "$owner/$repo #$number"
    }

    fun parseTarget(url: String): Target? {
        val match = prUrl.matchEntire(url.trim()) ?: return null
        val (owner, repo, number) = match.destructured
        if (repo == "." || repo == "..") return null
        return Target(owner.lowercase(Locale.ROOT), repo.lowercase(Locale.ROOT), number.toIntOrNull() ?: return null)
    }

    suspend fun collect(url: String): String = withContext(Dispatchers.IO) {
        val target = parseTarget(url) ?: throw IOException("Invalid GitHub pull request URL")
        val connection = URI.create(target.apiUrl).toURL().openConnection() as HttpsURLConnection
        val deadlineNanos = System.nanoTime() + 20_000_000_000L
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("User-Agent", "Muse-PR-Watcher")
            when (val status = connection.responseCode) {
                200 -> connection.inputStream.use { stream ->
                    val limit = 256 * 1024
                    val bytes = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8 * 1024)
                    while (true) {
                        ensureActive()
                        if (System.nanoTime() - deadlineNanos >= 0) throw IOException("GitHub response timed out")
                        val read = stream.read(chunk)
                        if (read == -1) break
                        if (bytes.size() + read > limit) throw IOException("GitHub response exceeds size limit")
                        bytes.write(chunk, 0, read)
                    }
                    parseSnapshot(bytes.toString(Charsets.UTF_8.name()), target.number)
                }
                403, 429 -> throw IOException("GitHub API access denied or rate limited (HTTP $status)")
                404 -> throw IOException("Public GitHub pull request not found (HTTP 404)")
                else -> throw IOException("GitHub API returned HTTP $status")
            }
        } finally {
            connection.disconnect()
        }
    }

    fun parseSnapshot(response: String, expectedNumber: Int): String {
        fun invalid(): Nothing = throw IOException("Unexpected GitHub pull request metadata")
        val json = try {
            Json.parseToJsonElement(response) as? JsonObject ?: invalid()
        } catch (_: IllegalArgumentException) {
            invalid()
        }
        fun string(name: String): String? = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun boolean(name: String): Boolean = (json[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid()
        fun integer(name: String): Int = (json[name] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?.takeIf { it >= 0 } ?: invalid()

        if (integer("number") != expectedNumber) invalid()
        val state = string("state")?.takeIf { it == "open" || it == "closed" } ?: invalid()
        val merged = boolean("merged")
        val draft = boolean("draft")
        val head = ((json["head"] as? JsonObject)?.get("sha") as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull?.takeIf(sha::matches) ?: invalid()
        val status = when {
            merged && state == "closed" -> "merged"
            merged -> invalid()
            state == "closed" -> "closed"
            draft -> "draft"
            else -> "open"
        }
        return listOf(status, head, integer("commits"), integer("changed_files"), integer("additions"), integer("deletions"))
            .joinToString("|")
    }

    fun summarize(url: String, previous: String, current: String, language: String): String {
        val target = requireNotNull(parseTarget(url))
        val before = decode(previous)
        val after = requireNotNull(decode(current))
        val zh = language.startsWith("zh", ignoreCase = true)
        val changes = buildList {
            if (before == null || before[0] != after[0]) {
                add(if (zh) "状态：${displayState(after[0], zh)}" else "State: ${displayState(after[0], zh)}")
            }
            if (before == null || before[1] != after[1]) {
                add(if (zh) "最新提交：${after[1].take(12)}" else "Head: ${after[1].take(12)}")
            }
            if (before == null || before.drop(2) != after.drop(2)) {
                add(
                    if (zh) "${after[2]} 个提交，${after[3]} 个文件，+${after[4]} / -${after[5]}"
                    else "${after[2]} commits, ${after[3]} files, +${after[4]} / -${after[5]}",
                )
            }
        }
        val prefix = if (zh) "GitHub PR 更新" else "GitHub PR update"
        return "$prefix: ${target.label}\n${changes.joinToString(" · ")}\n${target.webUrl}"
    }

    fun describeSnapshot(value: String, language: String): String {
        val parts = decode(value) ?: return ""
        val zh = language.startsWith("zh", ignoreCase = true)
        return "${displayState(parts[0], zh)} · ${parts[1].take(12)} · +${parts[4]} / -${parts[5]}"
    }

    private fun displayState(value: String, zh: Boolean): String = if (!zh) value else when (value) {
        "merged" -> "已合并"
        "closed" -> "已关闭"
        "draft" -> "草稿"
        else -> "开放"
    }

    private fun decode(value: String): List<String>? = value.split('|').takeIf { parts ->
        parts.size == 6 && parts[0] in setOf("open", "closed", "merged", "draft") &&
            sha.matches(parts[1]) && parts.drop(2).all(counts::matches)
    }
}
