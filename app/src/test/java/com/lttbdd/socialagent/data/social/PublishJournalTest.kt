package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.model.ReconcileResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class PublishJournalTest {
    private val success = PublishResult.Success("post", "https://example.com/post")

    @Test
    fun successfulReceiptRequiresACompleteConsistentChannelSpecificIdentity() {
        for ((type, id, url) in listOf(
            Triple(ChannelType.FACEBOOK, "123_456", "https://www.facebook.com/123_456"),
            Triple(ChannelType.FACEBOOK, "123_456", "https://www.facebook.com/permalink.php?story_fbid=456&id=123"),
            Triple(ChannelType.LINKEDIN, "urn:li:share:7", "https://www.linkedin.com/feed/update/urn:li:share:7/"),
            Triple(ChannelType.LINKEDIN, "urn:li:ugcPost:7", "https://www.linkedin.com/feed/update/urn:li:ugcPost:7/"),
        )) {
            val receipt = PublishReceipt(id, url)
            assertEquals(ReconcileResult.Found(id, url), receipt.successForReconciliation(type))
            for (invalid in listOf(
                receipt.copy(remotePostId = null), receipt.copy(url = null),
                receipt.copy(remotePostId = ""), receipt.copy(url = ""),
                receipt.copy(outcomeUnknown = true), receipt.copy(url = "https://attacker.example/post"),
                receipt.copy(url = url.replace("https:", "http:")), receipt.copy(url = url + "?extra=1"),
                receipt.copy(remotePostId = "wrong-id"),
            )) {
                assertEquals(ReconcileResult.Unavailable("context_unverifiable"), invalid.successForReconciliation(type))
            }
        }
        assertNull(PublishReceipt(outcomeUnknown = true).successForReconciliation(ChannelType.FACEBOOK))
    }

    @Test
    fun unknownAttemptKeepsDraftHashAcrossRestartWithoutPersistingContent() = runTest {
        val store = MemoryPublishReceiptStore()
        val draft = Draft("draft", "topic", ChannelType.FACEBOOK, "Đã duyệt", approved = true)
        runCatching {
            PublishJournal(store).publish(draft.channel, "key", draft) { createPost { throw SocketTimeoutException() } }
        }
        val receipt = PublishJournal(store).receiptForReconciliation(draft.channel, "key")
        assertEquals(draft.publishFingerprint(), receipt?.draftFingerprint)
        assertEquals(true, receipt?.outcomeUnknown)
        assertFalse(receipt.toString().contains(draft.text))
    }

    @Test
    fun successfulImageKeepsIdentityForReconciliationIfRoomWriteFailsLater() = runTest {
        val store = MemoryPublishReceiptStore()
        val draft = Draft("draft", "topic", ChannelType.LINKEDIN, "Đã duyệt", imageUri = "content://image", approved = true)
        PublishJournal(store).publish(draft.channel, "key", draft) {
            rememberImage("urn:li:image:known")
            createPost { success }
        }
        val receipt = PublishJournal(store).receiptForReconciliation(draft.channel, "key")
        assertEquals("urn:li:image:known", receipt?.imageUrn)
        assertEquals(draft.publishFingerprint(), receipt?.draftFingerprint)
        assertEquals(success.remotePostId, receipt?.remotePostId)
    }

    @Test
    fun sameKeyAcrossChannelsIsIndependentAndConcurrentCallsOnlyCreateOnce() = runTest {
        val journal = PublishJournal()
        var calls = 0
        for (type in ChannelType.entries) {
            val results = List(5) { async {
                journal.publish(type, "key") { createPost { calls++; success } }
            } }.awaitAll()
            assertTrue(results.all { it == success })
        }
        assertEquals(2, calls)
    }

    @Test
    fun unreadableReceiptStoreFailsBeforeSending() = runTest {
        val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
            override suspend fun read(key: String): PublishReceipt? = throw IOException()
            override suspend fun write(key: String, receipt: PublishReceipt) = error("Không ghi")
        }
        assertEquals(
            PublishResult.RetryableError(DESTINATION_STORAGE_ERROR),
            PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { error("Không gửi") },
        )
    }

    @Test
    fun storeCancellationIsPropagated() = runTest {
        val cancelled = CancellationException("Hủy")
        val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
            override suspend fun read(key: String): PublishReceipt? = throw cancelled
            override suspend fun write(key: String, receipt: PublishReceipt) = Unit
        }
        assertSame(cancelled, runCatching {
            PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { error("Không gửi") }
        }.exceptionOrNull())
    }

    @Test
    fun retryableResponsesAndNotSentExceptionsAllowAnotherAttemptAfterRestart() = runTest {
        for (failure in listOf(UnknownHostException(), ConnectException(), SSLHandshakeException("test"))) {
            val store = MemoryPublishReceiptStore()
            assertSame(failure, runCatching {
                PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { createPost { throw failure } }
            }.exceptionOrNull())
            assertEquals(success, PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { createPost { success } })
        }
        val store = MemoryPublishReceiptStore()
        val retry = PublishResult.RetryableError("rate_limited", 3000)
        assertEquals(retry, PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { createPost { retry } })
        assertEquals(success, PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { createPost { success } })
    }

    @Test
    fun postServerErrorNeverClearsDurableUnknownMarker() = runTest {
        var saved: PublishReceipt? = null
        val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
            override suspend fun read(key: String) = saved
            override suspend fun write(key: String, receipt: PublishReceipt) { saved = receipt }
        }
        assertTrue(runCatching {
            PublishJournal(store).publish(ChannelType.FACEBOOK, "key") {
                createPost { checkNotNull(checkPublishHttpStatus(503, "0", 0)) }
            }
        }.exceptionOrNull() is PublishOutcomeUnknownException)
        assertEquals(true, saved?.outcomeUnknown)
        assertTrue(runCatching {
            PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { error("Không gửi POST mới") }
        }.exceptionOrNull() is PublishOutcomeUnknownException)
        assertEquals(true, saved?.outcomeUnknown)
    }

    @Test
    fun timeoutOrCancellationAfterAttemptMarkNeverSendsAgainAfterRestart() = runTest {
        for (failure in listOf(SocketTimeoutException(), CancellationException("Hủy sau gửi"))) {
            val store = MemoryPublishReceiptStore()
            assertSame(failure, runCatching {
                PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { createPost { throw failure } }
            }.exceptionOrNull())
            assertTrue(runCatching {
                PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { error("Không gửi lại") }
            }.exceptionOrNull() is IOException)
        }
    }

    @Test
    fun failureToWriteAttemptMarkDoesNotCallPost() = runTest {
        val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
            override suspend fun read(key: String): PublishReceipt? = null
            override suspend fun write(key: String, receipt: PublishReceipt) { throw IOException("Đĩa lỗi") }
        }
        var sent = false
        assertTrue(runCatching {
            PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { createPost { sent = true; success } }
        }.exceptionOrNull() is IOException)
        assertFalse(sent)
    }

    @Test
    fun failureToSaveSuccessKeepsAttemptUnknownAfterRestart() = runTest {
        var saved: PublishReceipt? = null
        val store = object : PublishReceiptStore by MemoryPublishReceiptStore() {
            override suspend fun read(key: String) = saved
            override suspend fun write(key: String, receipt: PublishReceipt) {
                if (receipt.remotePostId != null) throw IOException("Đĩa lỗi")
                saved = receipt
            }
        }
        val journal = PublishJournal(store)
        assertTrue(runCatching {
            journal.publish(ChannelType.FACEBOOK, "key") { createPost { success } }
        }.exceptionOrNull() is IOException)
        assertEquals(success, journal.publish(ChannelType.FACEBOOK, "key") { error("Không gửi lại") })
        assertTrue(runCatching {
            PublishJournal(store).publish(ChannelType.FACEBOOK, "key") { error("Không gửi lại") }
        }.exceptionOrNull() is IOException)
    }
}
