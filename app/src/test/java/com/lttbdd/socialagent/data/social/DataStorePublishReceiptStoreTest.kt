package com.lttbdd.socialagent.data.social

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PublishResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DataStorePublishReceiptStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun oldReceiptWithoutDraftHashRemainsUnknownForManualReview() {
        val receipt = Json.decodeFromString<PublishReceipt>("""{"outcomeUnknown":true,"imageUrn":"urn:li:image:old"}""")
        assertTrue(receipt.outcomeUnknown)
        assertNull(receipt.draftFingerprint)
        assertEquals("urn:li:image:old", receipt.imageUrn)
    }

    @Test
    fun receiptImageUrnAndUnknownAttemptSurviveClosingAndReopeningDataStore() = runBlocking {
        val file = temporary.newFolder().resolve("receipts.preferences_pb")
        val firstJob = SupervisorJob()
        val first = DataStorePublishReceiptStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(firstJob + Dispatchers.IO), produceFile = { file },
        ))
        try {
            first.write("image", PublishReceipt(imageUrn = "urn:li:image:123"))
            first.write("unknown", PublishReceipt(outcomeUnknown = true))
            first.write("hash", PublishReceipt(outcomeUnknown = true, draftFingerprint = "test-hash"))
            assertTrue(runCatching {
                PublishJournal(first).publish(ChannelType.FACEBOOK, "unknown-task") {
                    createPost { checkNotNull(checkPublishHttpStatus(503, "0", 0)) }
                }
            }.exceptionOrNull() is PublishOutcomeUnknownException)
            val journal = PublishJournal(first)
            assertEquals(PublishResult.Success("post", "https://example.com/post"), journal.publish(ChannelType.FACEBOOK, "task") {
                createPost { PublishResult.Success("post", "https://example.com/post") }
            })
        } finally { firstJob.cancelAndJoin() }

        val secondJob = SupervisorJob()
        val second = DataStorePublishReceiptStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(secondJob + Dispatchers.IO), produceFile = { file },
        ))
        try {
            assertEquals("urn:li:image:123", second.read("image")?.imageUrn)
            assertEquals(true, second.read("unknown")?.outcomeUnknown)
            assertEquals("test-hash", second.read("hash")?.draftFingerprint)
            assertTrue(runCatching {
                PublishJournal(second).publish(ChannelType.FACEBOOK, "unknown-task") { error("Không gửi lại") }
            }.exceptionOrNull() is IOException)
            assertEquals(PublishResult.Success("post", "https://example.com/post"), PublishJournal(second).publish(ChannelType.FACEBOOK, "task") {
                error("Không gửi sau khi mở lại app")
            })
        } finally { secondJob.cancelAndJoin() }
    }

    @Test
    fun corruptFileDoesNotBecomeAnEmptyReceiptStore() = runBlocking {
        val file = temporary.newFolder().resolve("corrupt.preferences_pb")
        file.writeBytes(byteArrayOf(-1, -1, -1))
        val job = SupervisorJob()
        val store = DataStorePublishReceiptStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file },
        ))
        try {
            assertTrue(runCatching { store.read("task") }.exceptionOrNull() is IOException)
            assertEquals(PublishResult.RetryableError(DESTINATION_STORAGE_ERROR), PublishJournal(store).publish(ChannelType.FACEBOOK, "task") {
                error("Không gửi khi mất dấu chống trùng")
            })
        } finally { job.cancelAndJoin() }
    }
}
