package com.lttbdd.socialagent.data.comments

import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassifyingCommentSyncTest {
    private val events = mutableListOf<String>()

    @Test
    fun queuesClassificationAfterEverySyncAndKeepsSyncResult() = runTest {
        val expected = CommentSyncResult(hasFailures = true, shouldRetry = true)
        val sync = ClassifyingCommentSync(
            delegate = { events += "sync"; expected },
            scheduleClassification = { events += "classify" },
        )

        assertSame(expected, sync.sync())
        // Đồng bộ một phần thất bại vẫn xếp phân loại cho những bình luận đã lưu được.
        assertSame(expected, sync.sync())
        assertEquals(listOf("sync", "classify", "sync", "classify"), events)
    }

    @Test
    fun schedulingFailureDoesNotBreakSync() = runTest {
        val expected = CommentSyncResult()
        val sync = ClassifyingCommentSync(
            delegate = { expected },
            scheduleClassification = { throw IllegalStateException("WorkManager chưa sẵn sàng") },
        )

        assertSame(expected, sync.sync())
    }

    @Test
    fun failedSyncIsReportedAndDoesNotQueue() = runTest {
        val sync = ClassifyingCommentSync(
            delegate = { throw IOException("offline") },
            scheduleClassification = { events += "classify" },
        )

        val error = runCatching { sync.sync() }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals(emptyList<String>(), events)
    }
}
