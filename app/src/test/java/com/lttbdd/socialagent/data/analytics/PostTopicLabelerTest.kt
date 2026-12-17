package com.lttbdd.socialagent.data.analytics

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.ai.LlmClient
import com.lttbdd.socialagent.core.database.AppDatabase
import com.lttbdd.socialagent.core.database.entity.DraftEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.database.entity.PostTopicEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.ChatChunk
import com.lttbdd.socialagent.core.model.ChatRequest
import com.lttbdd.socialagent.core.model.ChatRole
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.ai.LlmException
import com.lttbdd.socialagent.data.ai.LlmFailure
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import com.lttbdd.socialagent.data.fake.FakeLlmClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Issue #67: gán chủ đề cho bài đã đăng bằng LLM giả, Room thật trong bộ nhớ. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PostTopicLabelerTest {

    private lateinit var db: AppDatabase
    private val llm = ScriptedLlm()
    private var demo = false

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun labeler() = PostTopicLabeler(
        postDao = db.postDao(),
        draftDao = db.draftDao(),
        metricsDao = db.metricsDao(),
        topicDao = db.topicDao(),
        llm = llm,
        isDemoMode = { demo },
        now = { NOW },
    )

    private fun AppDatabase.topicDao() = postTopicDao()

    @Test
    fun `labels each pending post once with the classification task and saves it`() = runTest {
        publish("p1", "r1", "Bài về mẹo chạy quảng cáo")
        llm.replies += """{"topic": "Quảng cáo"}"""

        val summary = labeler().labelPending()

        assertEquals(TopicLabelingSummary(labeled = 1, skipped = 0, stopped = false), summary)
        assertEquals("Quảng cáo", db.topicDao().get(ChannelType.FACEBOOK, "r1")?.label)
        val request = llm.requests.single()
        assertEquals(LlmTask.CLASSIFY_COMMENT, request.task)
        assertEquals(ChatRole.SYSTEM, request.messages[0].role)
        val user = Json.parseToJsonElement(request.messages[1].content).jsonObject
        assertEquals("Bài về mẹo chạy quảng cáo", user["post"]!!.jsonPrimitive.content)

        // Lượt sau không hỏi lại bài đã có nhãn.
        assertEquals(TopicLabelingSummary(0, 0, false), labeler().labelPending())
        assertEquals(1, llm.requests.size)
    }

    @Test
    fun `existing labels are sent and reused when only the case differs`() = runTest {
        db.topicDao().insertIfAbsent(PostTopicEntity(ChannelType.FACEBOOK, "old", "Tuyển dụng", NOW - 10))
        publish("p1", "r1", "Công ty đang tuyển lập trình viên")
        llm.replies += """{"topic": "tuyển DỤNG"}"""

        labeler().labelPending()

        val user = Json.parseToJsonElement(llm.requests.single().messages[1].content).jsonObject
        assertEquals(listOf("Tuyển dụng"), user["existing_labels"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Tuyển dụng", db.topicDao().get(ChannelType.FACEBOOK, "r1")?.label)
    }

    @Test
    fun `invalid JSON skips only that post and it stays unclassified for the next run`() = runTest {
        publish("p1", "r1", "Bài một", updatedAt = NOW - 1_000)
        publish("p2", "r2", "Bài hai", updatedAt = NOW - 2_000)
        llm.replies += "Không phải JSON"
        llm.replies += """{"topic": "Sự kiện"}"""

        val summary = labeler().labelPending()

        assertEquals(TopicLabelingSummary(labeled = 1, skipped = 1, stopped = false), summary)
        assertNull(db.topicDao().get(ChannelType.FACEBOOK, "r1"))
        assertEquals("Sự kiện", db.topicDao().get(ChannelType.FACEBOOK, "r2")?.label)

        llm.replies += """{"topic": "Tin tức"}"""
        labeler().labelPending()
        assertEquals("Tin tức", db.topicDao().get(ChannelType.FACEBOOK, "r1")?.label)
    }

    @Test
    fun `label with too many words is treated as a bad response`() = runTest {
        publish("p1", "r1", "Bài một")
        llm.replies += """{"topic": "Một hai ba bốn năm sáu"}"""

        val summary = labeler().labelPending()

        assertEquals(TopicLabelingSummary(labeled = 0, skipped = 1, stopped = false), summary)
        assertNull(db.topicDao().get(ChannelType.FACEBOOK, "r1"))
    }

    @Test
    fun `per post AI failure skips the post and continues`() = runTest {
        publish("p1", "r1", "Bài một", updatedAt = NOW - 1_000)
        publish("p2", "r2", "Bài hai", updatedAt = NOW - 2_000)
        llm.errors += LlmException(LlmFailure.CONTENT_BLOCKED)
        llm.replies += """{"topic": "Sự kiện"}"""

        val summary = labeler().labelPending()

        assertEquals(TopicLabelingSummary(labeled = 1, skipped = 1, stopped = false), summary)
    }

    @Test
    fun `service failure stops the run without saving anything`() = runTest {
        publish("p1", "r1", "Bài một", updatedAt = NOW - 1_000)
        publish("p2", "r2", "Bài hai", updatedAt = NOW - 2_000)
        llm.errors += LlmException(LlmFailure.BUDGET_DAILY_EXCEEDED)

        val summary = labeler().labelPending()

        assertEquals(TopicLabelingSummary(labeled = 0, skipped = 0, stopped = true), summary)
        assertEquals(1, llm.requests.size)
        assertNull(db.topicDao().get(ChannelType.FACEBOOK, "r1"))
        assertNull(db.topicDao().get(ChannelType.FACEBOOK, "r2"))
    }

    @Test
    fun `missing AI configuration stops the run`() = runTest {
        publish("p1", "r1", "Bài một")
        llm.errors += LlmException(LlmFailure.MISSING_CONFIGURATION)

        assertTrue(labeler().labelPending().stopped)
    }

    @Test
    fun `demo mode never calls the AI`() = runTest {
        publish("p1", "r1", "Bài một")
        demo = true

        val summary = labeler().labelPending()

        assertTrue(summary.stopped)
        assertTrue(llm.requests.isEmpty())
    }

    @Test
    fun `failing to read demo mode is treated as demo`() = runTest {
        publish("p1", "r1", "Bài một")
        val failing = PostTopicLabeler(
            db.postDao(), db.draftDao(), db.metricsDao(), db.topicDao(), llm,
            isDemoMode = { throw IllegalStateException("datastore") },
            now = { NOW },
        )

        assertTrue(failing.labelPending().stopped)
        assertTrue(llm.requests.isEmpty())
    }

    @Test
    fun `demo posts, posts without metrics, without text or too old are not sent`() = runTest {
        publish("demo", "r-demo", "Bài demo", key = "${DEMO_PUBLISH_KEY_PREFIX}1")
        publish("no-metrics", "r-nm", "Chưa có số liệu", withMetrics = false)
        publish("blank", "r-blank", "   ")
        publish("old", "r-old", "Bài cũ", updatedAt = NOW - 91 * DAY)
        publish("queued", "r-q", "Chưa đăng", status = PostStatus.QUEUED)

        val summary = labeler().labelPending()

        assertEquals(TopicLabelingSummary(0, 0, false), summary)
        assertTrue(llm.requests.isEmpty())
    }

    @Test
    fun `newest post is labeled first and a run is capped`() = runTest {
        repeat(PostTopicLabeler.MAX_POSTS_PER_RUN + 2) { i ->
            publish("p$i", "r$i", "Bài số $i", updatedAt = NOW - (i + 1) * 1_000L)
        }
        repeat(PostTopicLabeler.MAX_POSTS_PER_RUN + 2) { llm.replies += """{"topic": "Chủ đề"}""" }

        val summary = labeler().labelPending()

        assertEquals(PostTopicLabeler.MAX_POSTS_PER_RUN, summary.labeled)
        assertTrue(llm.requests.first().messages[1].content.contains("Bài số 0"))
        val firstSkipped = "Bài số ${PostTopicLabeler.MAX_POSTS_PER_RUN}"
        assertFalse(llm.requests.any { it.messages[1].content.contains(firstSkipped) })
    }

    @Test
    fun `long posts are truncated before being sent`() = runTest {
        publish("p1", "r1", "x".repeat(PostTopicLabeler.MAX_POST_CHARS + 500))
        llm.replies += """{"topic": "Dài"}"""

        labeler().labelPending()

        val user = Json.parseToJsonElement(llm.requests.single().messages[1].content).jsonObject
        assertEquals(PostTopicLabeler.MAX_POST_CHARS, user["post"]!!.jsonPrimitive.content.length)
    }

    private suspend fun publish(
        id: String,
        remoteId: String,
        text: String,
        updatedAt: Long = NOW - 1_000,
        key: String = "v1:$id",
        status: PostStatus = PostStatus.PUBLISHED,
        withMetrics: Boolean = true,
    ) {
        db.draftDao().upsert(DraftEntity("d-$id", "t-$id", ChannelType.FACEBOOK, text, null, null, true, updatedAt))
        db.postDao().insertIfAbsent(
            PostEntity(
                id, "d-$id", ChannelType.FACEBOOK, status, key, remoteId.takeIf { status == PostStatus.PUBLISHED },
                null, null, 1, updatedAt - 10, updatedAt,
            ),
        )
        if (withMetrics) {
            db.metricsDao().insert(MetricsSnapshotEntity(0, ChannelType.FACEBOOK, remoteId, 1, 0, 0, 10, updatedAt + 1))
        }
    }

    /** LLM giả: trả lần lượt [errors] (ném) rồi [replies]; ghi lại mọi request. */
    private class ScriptedLlm : LlmClient by FakeLlmClient() {
        val replies = ArrayDeque<String>()
        val errors = ArrayDeque<Exception>()
        val requests = mutableListOf<ChatRequest>()

        override fun streamChat(request: ChatRequest): Flow<ChatChunk> = flow {
            requests += request
            errors.removeFirstOrNull()?.let { throw it }
            emit(ChatChunk(replies.removeFirst()))
        }
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1_000
        const val NOW = 1_800_000_000_000L
    }
}
