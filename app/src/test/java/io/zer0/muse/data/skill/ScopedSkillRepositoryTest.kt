package io.zer0.muse.data.skill

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.tools.SkillImporter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScopedSkillRepositoryTest {
    @Test
    fun privateSkillIsAvailableOnlyToItsOwnerAndCanBeDisabledOrRemoved() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            val repository = SkillRepository(db.skillDao(), db.scopedSkillDao())
            val owner = SkillOwner("writer", "work")
            val otherSpace = SkillOwner("writer", "home")
            val otherAssistant = SkillOwner("reader", "work")
            val privateId = SCOPED_SKILL_ID_PREFIX + "example"
            val skill = SkillEntity(
                id = privateId,
                name = "Review notes",
                description = "",
                implementationKotlin = SkillImporter.encodePromptText("Summarize the next steps."),
                sourceSessionId = "source-chat",
                sourceMessageId = "source-reply",
            )
            repository.upsert(SkillEntity(id = "shared", name = "Shared", description = ""))
            repository.insertOwned(owner, skill)

            for (other in listOf(otherSpace, otherAssistant)) {
                assertTrue(repository.observeOwned(other).first().isEmpty())
                assertNull(repository.getOwned(other, privateId))
                assertFalse(repository.setOwnedEnabled(other, privateId, false))
                assertFalse(repository.deleteOwned(other, privateId))
            }
            assertEquals(listOf("shared"), repository.observeAll.first().map { it.id })
            assertEquals(listOf("shared"), repository.listEnabled().map { it.id })
            assertTrue(repository.listEnabledByIds(listOf(privateId)).isEmpty())
            assertNull(repository.getById(privateId))
            repository.setEnabled(privateId, false)
            repository.delete(privateId)
            val sharedOverwrite = runCatching { repository.upsert(skill.copy(sourceSessionId = "")) }
            assertTrue(sharedOverwrite.exceptionOrNull() is IllegalArgumentException)

            val stored = requireNotNull(repository.getOwned(owner, privateId))
            assertEquals("source-chat", stored.sourceSessionId)
            assertEquals("source-reply", stored.sourceMessageId)
            assertTrue(stored.enabled)
            assertTrue(repository.setOwnedEnabled(owner, privateId, false))
            assertFalse(requireNotNull(repository.getOwned(owner, privateId)).enabled)
            assertTrue(repository.deleteOwned(owner, privateId))
            assertNull(repository.getOwned(owner, privateId))
        } finally {
            db.close()
        }
    }
}
