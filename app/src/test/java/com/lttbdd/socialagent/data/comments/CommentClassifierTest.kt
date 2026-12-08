package com.lttbdd.socialagent.data.comments

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.dao.CommentKey
import com.lttbdd.socialagent.core.database.entity.CommentEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.CommentStatus
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Issue #43: phân loại bình luận chưa có nhãn bằng LlmClient giả, Room thật (file) để kiểm tra mở lại app. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CommentClassifierTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase

    /** Gọi AI theo thứ tự; mỗi phần tử là hàm trả nhãn hoặc ném lỗi cho đúng bình luận đó. */
    private val calls = mutableListOf<Comment>()
    private var answer: suspend (Comment) -> CommentCategory = { error("Không được gọi AI") }

    private val llm = object : LlmClient by FakeLlmClient() {
        override suspend fun classifyComment(comment: Comment): CommentCategory {
            calls += comment
            return answer(comment)
        }
    }

    private fun openDatabase() = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME).build()

    private fun classifier() = CommentClassifier(db.commentClassificationDao(), llm)

    @Before
    fun setUp() {
        context.deleteDatabase(DB_NAME)
        db = openDatabase()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun fiveLabelsFromBothChannelsPersistAfterReopenAndResyncWithoutCallingAiAgain() = runTest {
        // Văn bản chính là nhãn mong đợi; xen kẽ Facebook/LinkedIn và đủ ba trạng thái xử lý.
        val rows = CommentCategory.entries.mapIndexed { index, category ->
            row(
                channel = ChannelType.entries[index % 2],
                id = "c$index",
                text = category.name,
                status = CommentStatus.entries[index % CommentStatus.entries.size],
                createdAt = index.toLong(),
            )
        }
        db.commentDao().upsertAll(rows)
        answer = { CommentCategory.valueOf(it.text) }

        val summary = classifier().classifyPending()

        assertEquals(CommentClassificationSummary(classified = 5, skipped = 0, stopped = false), summary)
        assertEquals(setOf(ChannelType.FACEBOOK, ChannelType.LINKEDIN), calls.map { it.channel }.toSet())

        // Mở lại app: nhãn còn nguyên, trạng thái xử lý không đổi.
        db.close()
        db = openDatabase()
        val expected = rows.map { it.copy(category = CommentCategory.valueOf(it.text)) }.toSet()
        assertEquals(expected, db.commentDao().observe().first().toSet())

        // Đồng bộ lại cùng bình luận (mạng trả status mặc định) không xóa nhãn và không gọi AI lần nữa.
        db.commentDao().syncFromRemote(rows.map { it.copy(status = CommentStatus.NEW) })
        calls.clear()
        answer = { error("Bình luận đã có nhãn, không được gọi AI") }
        assertEquals(CommentClassificationSummary(0, 0, stopped = false), classifier().classifyPending())
        assertEquals(emptyList<Comment>(), calls)
        assertEquals(expected, db.commentDao().observe().first().toSet())
    }

    @Test
    fun perCommentFailuresAreSkippedAndRetriedNextRunWhileOthersStillGetLabels() = runTest {
        val bad = listOf(
            LlmFailure.INVALID_RESPONSE,
            LlmFailure.CONTENT_BLOCKED,
            LlmFailure.EMPTY_RESPONSE,
            LlmFailure.INCOMPLETE_RESPONSE,
        ).mapIndexed { index, failure -> row(ChannelType.LINKEDIN, failure.name, createdAt = 10L + index) }
        val good = row(ChannelType.FACEBOOK, "good", createdAt = 0L)
        db.commentDao().upsertAll(bad + good)
        answer = { comment ->
            if (comment.id == good.id) CommentCategory.PRAISE else throw LlmException(LlmFailure.valueOf(comment.id))
        }

        val summary = classifier().classifyPending()

        assertEquals(CommentClassificationSummary(classified = 1, skipped = 4, stopped = false), summary)
        // Mỗi bình luận chỉ được thử một lần trong một lượt.
        assertEquals(5, calls.size)
        val stored = db.commentDao().observe().first().associateBy { it.id }
        assertEquals(5, stored.size)
        assertEquals(CommentCategory.PRAISE, stored.getValue(good.id).category)
        bad.forEach { assertNull(stored.getValue(it.id).category) }

        // Lượt sau AI trả nhãn hợp lệ: các bình luận lỗi được phân loại, bình luận đã có nhãn không gửi lại.
        calls.clear()
        answer = { CommentCategory.FEEDBACK }
        assertEquals(CommentClassificationSummary(4, 0, stopped = false), classifier().classifyPending())
        assertEquals(bad.map { it.id }.toSet(), calls.map { it.id }.toSet())
        assertEquals(emptyList<CommentKey>(), db.commentClassificationDao().unclassifiedKeys())
    }

    @Test
    fun unavailableAiStopsTheRunWithoutSendingRemainingComments() = runTest {
        val unavailable = listOf(
            LlmException(LlmFailure.MISSING_CONFIGURATION),
            LlmException(LlmFailure.MISSING_API_KEY),
            LlmException(LlmFailure.AUTHENTICATION),
            LlmException(LlmFailure.NETWORK),
            LlmException(LlmFailure.TIMEOUT),
            LlmException(LlmFailure.RATE_LIMIT),
            LlmException(LlmFailure.SERVER),
            LlmException(LlmFailure.BUDGET_DAILY_EXCEEDED),
            IllegalStateException("lỗi lạ"),
        )
        val rows = (1..3).map { row(ChannelType.entries[it % 2], "c$it", createdAt = it.toLong()) }
        db.commentDao().upsertAll(rows)

        for (error in unavailable) {
            calls.clear()
            answer = { throw error }
            assertEquals(CommentClassificationSummary(0, 0, stopped = true), classifier().classifyPending())
            assertEquals("$error phải dừng sau lần gọi đầu", 1, calls.size)
        }
        // Bình luận vẫn hiện trong hộp thư ở trạng thái chưa phân loại.
        assertEquals(rows.toSet(), db.commentDao().observe().first().toSet())

        // Dịch vụ khả dụng lại: lượt sau xử lý hết.
        answer = { CommentCategory.QUESTION }
        assertEquals(CommentClassificationSummary(3, 0, stopped = false), classifier().classifyPending())
    }

    @Test
    fun newestCommentsAreClassifiedFirst() = runTest {
        db.commentDao().upsertAll(
            listOf(
                row(ChannelType.FACEBOOK, "old", createdAt = 1L),
                row(ChannelType.LINKEDIN, "new", createdAt = 3L),
                row(ChannelType.FACEBOOK, "mid", createdAt = 2L),
            ),
        )
        answer = { CommentCategory.PRAISE }
        classifier().classifyPending()
        assertEquals(listOf("new", "mid", "old"), calls.map { it.id })
    }

    @Test
    fun labelForTextEditedWhileWaitingIsDiscardedAndNewTextIsClassifiedNextRun() = runTest {
        val original = row(ChannelType.FACEBOOK, "1", text = "Giá bao nhiêu?")
        db.commentDao().upsertAll(listOf(original))
        answer = {
            // Người viết sửa bình luận trong lúc AI đang xử lý bản cũ.
            db.commentDao().syncFromRemote(listOf(original.copy(text = "Sản phẩm tệ quá")))
            CommentCategory.QUESTION
        }

        assertEquals(CommentClassificationSummary(0, 0, stopped = false), classifier().classifyPending())
        assertNull(db.commentDao().observe().first().single().category)

        answer = { comment ->
            assertEquals("Sản phẩm tệ quá", comment.text)
            CommentCategory.NEGATIVE
        }
        classifier().classifyPending()
        assertEquals(CommentCategory.NEGATIVE, db.commentDao().observe().first().single().category)
    }

    @Test
    fun commentsSyncedDuringRunAreClassifiedAndDeletedOnesAreSkipped() = runTest {
        val first = row(ChannelType.FACEBOOK, "first", createdAt = 2L)
        val removed = row(ChannelType.LINKEDIN, "removed", createdAt = 1L)
        val late = row(ChannelType.LINKEDIN, "late", createdAt = 0L)
        db.commentDao().upsertAll(listOf(first, removed))
        answer = { comment ->
            if (comment.id == first.id) {
                // Trong lúc chạy: kênh LinkedIn bị ngắt (xóa bình luận) rồi đồng bộ lại có bình luận mới.
                db.commentDao().deleteByChannel(ChannelType.LINKEDIN)
                db.commentDao().syncFromRemote(listOf(late))
            }
            CommentCategory.SPAM
        }

        assertEquals(CommentClassificationSummary(2, 0, stopped = false), classifier().classifyPending())
        assertEquals(listOf(first.id, late.id), calls.map { it.id })
        assertEquals(emptyList<CommentKey>(), db.commentClassificationDao().unclassifiedKeys())
    }

    private fun row(
        channel: ChannelType,
        id: String,
        text: String = "comment",
        status: CommentStatus = CommentStatus.NEW,
        createdAt: Long = 100L,
    ) = CommentEntity(id, channel, "post", "Author", text, createdAt, null, status)

    private companion object {
        const val DB_NAME = "comment-classifier-test"
    }
}
