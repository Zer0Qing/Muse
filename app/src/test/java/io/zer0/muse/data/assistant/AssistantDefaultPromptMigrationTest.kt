package io.zer0.muse.data.assistant

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.data.session.MuseDb
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AssistantDefaultPromptMigrationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var db: MuseDb
    private lateinit var repository: AssistantRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).allowMainThreadQueries().build()
        repository = AssistantRepository(db.assistantDao(), context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun updatesUntouchedDefaultPromptDuringNormalStartup() = runBlocking {
        for (version in listOf("v5", "v6")) {
            for (locale in listOf("zh", "en")) {
                val oldPrompt = context.assets.open("prompt_templates/legacy/default_persona_${locale}_$version.prompt")
                    .bufferedReader().use { it.readText() }
                repository.upsert(AssistantEntity(id = "default", name = "Muse", systemPrompt = oldPrompt))
                repository.ensureDefaultExists(preferredDefaultId = "default")
                val current = repository.getById("default")?.systemPrompt
                assertNotEquals(oldPrompt, current)
                assertEquals(repository.loadDefaultPrompt(), current)
            }
        }
    }

    @Test
    fun keepsEditedDefaultPromptAndNewAssistantSettings() = runBlocking {
        val oldPrompt = context.assets.open("prompt_templates/legacy/default_persona_zh_v6.prompt")
            .bufferedReader().use { it.readText() }
        val edited = oldPrompt + "\n请用粤语回答。"
        repository.upsert(AssistantEntity(id = "default", name = "Muse", systemPrompt = edited))
        repository.upsert(AssistantEntity(id = "other", name = "Other", systemPrompt = oldPrompt))
        repository.ensureDefaultExists(preferredDefaultId = "default")
        assertEquals(edited, repository.getById("default")?.systemPrompt)
        assertEquals(oldPrompt, repository.getById("other")?.systemPrompt)
    }
}
