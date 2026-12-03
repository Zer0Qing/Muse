package io.zer0.muse.crash

import org.junit.Assert.assertEquals
import org.junit.Test

class CrashShareSummaryTest {
    @Test
    fun `legacy text yields exception types and retraceable frames only`() {
        val text = """
            Thread: private-user (id=42)
            Heap: used 30MB / max 96MB
            java.lang.IllegalStateException: conversation text and sample-private
                at io.zer0.muse.Work.run(/data/private/Work.kt:42)
                at qec${'$'}a0.invokeSuspend(SourceFile:12)
                at external.private.Name.run(Secret.java:9)
            request: https://sample.invalid/path?secret=sample-private
            Caused by: okhttp3.internal.http2.StreamResetException: sample-private
                at okhttp3.internal.http2.Http2Stream.takeHeaders(Unknown Source)
        """.trimIndent()
        val expected = """
            Heap: used 30MB / max 96MB
            java.lang.IllegalStateException
                at io.zer0.muse.Work.run(SourceFile:42)
                at qec${'$'}a0.invokeSuspend(SourceFile:12)
            Caused by: okhttp3.internal.http2.StreamResetException
                at okhttp3.internal.http2.Http2Stream.takeHeaders(Unknown Source)
        """.trimIndent()
        assertEquals(expected, CrashShareSummary.fromTrace(text))
    }

    @Test
    fun `unrecognized reports never fall back to exporting free text`() {
        assertEquals("stack=unavailable", CrashShareSummary.fromTrace("private note from an old crash log"))
    }
}
