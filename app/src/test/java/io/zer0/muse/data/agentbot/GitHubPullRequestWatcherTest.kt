package io.zer0.muse.data.agentbot

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubPullRequestWatcherTest {
    @Test
    fun `target maps only canonical public GitHub pull request links to the fixed API host`() {
        val target = GitHubPullRequestWatcher.parseTarget("https://github.com/Project/Repo/pull/17/")
        assertEquals("https://api.github.com/repos/project/repo/pulls/17", target?.apiUrl)
        listOf(
            "https://github.com.attacker.test/project/repo/pull/17",
            "https://github.com@attacker.test/project/repo/pull/17",
            "https://github.com/project/../pull/17",
            "https://github.com/project/repo/pull/17?x=y",
            "https://github.com/project/repo/pull/9999999999",
            "https://github.com/project/repo/pull/17/files",
            "http://github.com/project/repo/pull/17",
        ).forEach { assertNull(it, GitHubPullRequestWatcher.parseTarget(it)) }
    }

    @Test
    fun `authored fields are ignored while movement is summarized deterministically`() {
        val old = GitHubPullRequestWatcher.parseSnapshot(response(title = "hello"), 17)
        assertEquals(old, GitHubPullRequestWatcher.parseSnapshot(response(title = "untrusted body"), 17))
        val current = GitHubPullRequestWatcher.parseSnapshot(response(state = "closed", merged = true), 17)
        val message = GitHubPullRequestWatcher.summarize(
            "https://github.com/project/repo/pull/17", old, current, "en",
        )
        assertTrue(message.contains("State: merged"))
        assertFalse(message.contains("untrusted"))
        assertFalse(message.contains("Head:"))
        assertTrue(message.endsWith("https://github.com/project/repo/pull/17"))
    }

    @Test
    fun `malformed or mismatched metadata is rejected`() {
        assertThrows(IOException::class.java) { GitHubPullRequestWatcher.parseSnapshot(response(), 16) }
        assertThrows(IOException::class.java) { GitHubPullRequestWatcher.parseSnapshot(response(merged = true), 17) }
        assertThrows(IOException::class.java) {
            GitHubPullRequestWatcher.parseSnapshot(response().replace("12", "\"12\""), 17)
        }
    }

    private fun response(title: String = "untrusted", state: String = "open", merged: Boolean = false) = """
        {
            "number": 17, "state": "$state", "merged": $merged, "draft": false,
            "head": { "sha": "${"a".repeat(40)}" },
            "commits": 2, "changed_files": 3, "additions": 12, "deletions": 7,
            "title": "$title", "body": "untrusted"
        }
    """.trimIndent()
}
