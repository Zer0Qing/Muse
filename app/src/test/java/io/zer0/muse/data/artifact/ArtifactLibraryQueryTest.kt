package io.zer0.muse.data.artifact

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ArtifactLibraryQueryTest {
    @Test
    fun filtersBeforeLimitAndJoinsSourceTitle() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            db.sessionDao().insert(SessionEntity(id = "session", title = "换机_记录 Москва[*]", createdAt = 1, updatedAt = 1))
            val dao = db.artifactDao()
            dao.upsert(ArtifactEntity("recent", "session", "msg1", "Recent", "document", createdAt = 10))
            dao.upsert(ArtifactEntity("older", "session", "msg2", "Older", "code", language = "svg", createdAt = 1))

            assertTrue(dao.observeLibraryHasItems().first())
            val web = dao.observeLibraryPage(artifactLibrarySearchPattern("换机_记录 москва[*]"), "WEB", 1).first().single()
            assertEquals("older", web.artifact.id)
            assertEquals("换机_记录 Москва[*]", web.sourceSessionTitle)
            assertEquals("recent", dao.observeLibraryPage("", "ALL", 1).first().single().artifact.id)
        } finally {
            db.close()
        }
    }
}
