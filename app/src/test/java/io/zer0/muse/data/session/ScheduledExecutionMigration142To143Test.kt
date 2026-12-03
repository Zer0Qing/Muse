package io.zer0.muse.data.session

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduledExecutionMigration142To143Test {
    @Test
    fun existingExecutionKeepsItsResultWithoutCreatingPendingDelivery() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .callback(object : SupportSQLiteOpenHelper.Callback(142) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE sessions (id TEXT PRIMARY KEY NOT NULL)")
                    db.execSQL("CREATE TABLE bot_task_runs (runId TEXT PRIMARY KEY NOT NULL)")
                    db.execSQL("CREATE TABLE bot_routines (routineId TEXT PRIMARY KEY NOT NULL)")
                    db.execSQL("CREATE TABLE bot_tasks (taskId TEXT PRIMARY KEY NOT NULL)")
                    db.execSQL("CREATE TABLE skills (id TEXT PRIMARY KEY NOT NULL)")
                    db.execSQL(
                        """
                        CREATE TABLE scheduled_task_executions (
                            id TEXT PRIMARY KEY NOT NULL,
                            task_id TEXT NOT NULL,
                            executed_at INTEGER NOT NULL,
                            status TEXT NOT NULL DEFAULT 'success',
                            reply_summary TEXT NOT NULL DEFAULT '',
                            error_message TEXT NOT NULL DEFAULT ''
                        )
                        """.trimIndent(),
                    )
                    db.execSQL("CREATE INDEX index_scheduled_task_executions_task_id ON scheduled_task_executions(task_id)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            val db = helper.writableDatabase
            db.execSQL(
                "INSERT INTO scheduled_task_executions (id, task_id, executed_at, reply_summary) " +
                    "VALUES ('prior', 'task', 100, 'Existing reply')",
            )
            db.execSQL("INSERT INTO sessions (id) VALUES ('existing-session')")
            db.execSQL("INSERT INTO bot_task_runs (runId) VALUES ('existing-run')")
            db.execSQL("INSERT INTO bot_routines (routineId) VALUES ('existing-routine')")
            db.execSQL("INSERT INTO bot_tasks (taskId) VALUES ('existing-task')")
            db.execSQL("INSERT INTO skills (id) VALUES ('existing-skill')")

            MuseDbMigrations.MIGRATION_142_143.migrate(db)

            db.query(
                "SELECT teach_profile, owner_assistant_id, owner_space_id, source_session_id, source_message_id " +
                    "FROM skills WHERE id = 'existing-skill'",
            ).use { row ->
                assertTrue(row.moveToFirst())
                repeat(5) { assertEquals("", row.getString(it)) }
            }
            db.query(
                "SELECT reply_summary, notice_title, notice_due_at, notice_attempts, battery_baseline, result_assistant_id, result_session_id " +
                    "FROM scheduled_task_executions WHERE id = 'prior'",
            ).use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("Existing reply", row.getString(0))
                assertTrue(row.isNull(1))
                assertEquals(0L, row.getLong(2))
                assertEquals(0, row.getInt(3))
                assertTrue(row.isNull(4))
                assertEquals("", row.getString(5))
                assertEquals("", row.getString(6))
            }
            db.query(
                "SELECT name FROM sqlite_master WHERE type = 'index' " +
                    "AND name = 'index_scheduled_task_executions_notice_due_at'",
            ).use { rows -> assertTrue(rows.moveToFirst()) }
            db.query("SELECT external_a2a_session FROM sessions WHERE id = 'existing-session'").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM a2a_task_receipts").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(0))
            }
            db.query("SELECT COUNT(*) FROM a2a_context_bindings").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(0))
            }
            db.query("SELECT run_step_by_step, owner_space_id FROM bot_routines WHERE routineId = 'existing-routine'").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(0))
                assertEquals("", row.getString(1))
            }
            db.query("SELECT scoped_skill_space_id FROM bot_tasks WHERE taskId = 'existing-task'").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("", row.getString(0))
            }
            db.query("SELECT COUNT(*) FROM bot_routine_workflow_runs").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(0))
            }
            db.query(
                "SELECT model_responses, model_reported_responses, model_input_tokens, model_output_tokens, device_workflow_id " +
                    "FROM bot_task_runs WHERE runId = 'existing-run'",
            ).use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(0, row.getInt(0))
                assertEquals(0, row.getInt(1))
                assertEquals(0L, row.getLong(2))
                assertEquals(0L, row.getLong(3))
                assertEquals("", row.getString(4))
            }
        }
    }
}
