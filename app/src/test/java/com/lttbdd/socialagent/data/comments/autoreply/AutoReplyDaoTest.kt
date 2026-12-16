package com.lttbdd.socialagent.data.comments.autoreply

import android.app.Application
import androidx.room.Room
import com.lttbdd.socialagent.core.database.AppDatabase
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.model.ChannelType
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AutoReplyDaoTest {
    @Test fun unownedThenManualAttemptPersistsCurrentTargetAfterSuccessAndReopen() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "manual-target-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var db = open()
        try {
            var store = RoomAutoReplyStore(db.autoReplyDao())
            store.unowned(sampleComment.copy(remotePostId = "old-post"), 200)
            val unrelated = sampleComment.copy(id = "other")
            store.unowned(unrelated, 200)
            val otherChannel = sampleComment.copy(channel = ChannelType.LINKEDIN)
            store.unowned(otherChannel, 200)
            store.manualAttempt(sampleComment, "123", 100)
            val pending = store.decision(sampleComment.channel, sampleComment.id)!!
            assertEquals("123", pending.accountId)
            assertEquals(sampleComment.remotePostId, pending.remotePostId)
            assertEquals(AutoReplyOutcome.UNKNOWN, pending.outcome)
            assertEquals(AutoReplyReason.DELIVERY_UNKNOWN, pending.reason)
            assertEquals(201L, pending.atMillis)
            assertEquals("", store.decision(unrelated.channel, unrelated.id)!!.accountId)
            assertEquals("", store.decision(otherChannel.channel, otherChannel.id)!!.accountId)
            store.finish(sampleComment, AutoReplyOutcome.REPLIED, AutoReplyReason.SENT, 300, pending.atMillis)
            db.close()
            db = open()
            store = RoomAutoReplyStore(db.autoReplyDao())
            val sent = store.decision(sampleComment.channel, sampleComment.id)!!
            assertEquals("123", sent.accountId)
            assertEquals(sampleComment.remotePostId, sent.remotePostId)
            assertEquals(AutoReplyOutcome.REPLIED, sent.outcome)
            assertEquals(AutoReplyReason.SENT, sent.reason)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun blockedManualAttemptNeverRewritesUnknownOrRepliedMetadata() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val store = RoomAutoReplyStore(db.autoReplyDao())
            store.manualAttempt(sampleComment, "123", 200)
            val unknown = store.decision(sampleComment.channel, sampleComment.id)!!
            val changedTarget = sampleComment.copy(remotePostId = "different-post")
            assertTrue(runCatching { store.manualAttempt(changedTarget, "different-owner", 300) }.isFailure)
            assertEquals(unknown, store.decision(sampleComment.channel, sampleComment.id))
            store.finish(sampleComment, AutoReplyOutcome.REPLIED, AutoReplyReason.SENT, 400, unknown.atMillis)
            val replied = store.decision(sampleComment.channel, sampleComment.id)!!
            assertTrue(runCatching { store.manualAttempt(changedTarget, "different-owner", 500) }.isFailure)
            assertEquals(replied, store.decision(sampleComment.channel, sampleComment.id))
        } finally { db.close() }
    }

    @Test fun reconciliationSurvivesReopenAndNeverReenqueuesAuto() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "review-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var db = open()
        try {
            var dao = RoomAutoReplyStore(db.autoReplyDao())
            dao.saveConfig(sampleConfig.copy(revision = 0L), 100)
            val config = dao.config(sampleConfig.channel, "123")!!
            assertTrue(dao.claim(config, sampleComment, 200))
            assertTrue(dao.beginSend(config, sampleComment))
            val unknown = dao.decision(sampleComment.channel, sampleComment.id)!!
            assertTrue(dao.resolveDecision(unknown, false, 300))
            db.close()
            db = open()
            dao = RoomAutoReplyStore(db.autoReplyDao())
            assertEquals(AutoReplyReason.RESOLVED_NOT_SENT, dao.decision(sampleComment.channel, sampleComment.id)!!.reason)
            assertFalse(dao.claim(config, sampleComment, 400))
            dao.manualAttempt(sampleComment, "123", 500)
            assertFalse(dao.resolveDecision(unknown, false, 600))
            val manualUnknown = dao.decision(sampleComment.channel, sampleComment.id)!!
            assertTrue(dao.resolveDecision(manualUnknown, true, 700))
            assertTrue(runCatching { dao.manualAttempt(sampleComment, "123", 800) }.isFailure)
            dao.finish(sampleComment, AutoReplyOutcome.UNKNOWN, AutoReplyReason.DELIVERY_UNKNOWN, 900, unknown.atMillis)
            assertEquals(AutoReplyOutcome.REPLIED, dao.decision(sampleComment.channel, sampleComment.id)!!.outcome)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun accountCleanupDisablesOnlyTargetAndChannelCleanupPreservesDedupe() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = RoomAutoReplyStore(db.autoReplyDao())
            dao.saveConfig(sampleConfig.copy(revision = 0L), 100)
            dao.saveConfig(sampleConfig.copy(accountId = "999", revision = 0L), 100)
            dao.saveFaq(sampleFaq)
            dao.saveFaq(sampleFaq.copy(id = "other", accountId = "999"))
            val old = dao.config(sampleConfig.channel, "123")!!
            assertTrue(dao.claim(old, sampleComment, 200))
            assertTrue(dao.beginSend(old, sampleComment))
            val cleanup = com.lttbdd.socialagent.data.repository.LocalChannelDataCleanup(db, autoReplies = dao)
            cleanup.clearAccount(sampleConfig.channel, "123", "disconnect-one")
            assertFalse(dao.config(sampleConfig.channel, "123")!!.enabled)
            assertTrue(dao.config(sampleConfig.channel, "999")!!.enabled)
            assertEquals(listOf("other"), dao.faqs().first().map { it.id })
            assertTrue(runCatching { dao.saveConfig(old, 300) }.isFailure)
            assertTrue(runCatching { dao.manualAttempt(sampleComment, "123", 300) }.isFailure)
            cleanup.clear(sampleConfig.channel, "disconnect-last")
            assertTrue(dao.faqs().first().isEmpty())
            assertTrue(dao.configs().first().none { it.enabled })
            val reconnect = dao.config(sampleConfig.channel, "999")!!
            dao.saveConfig(reconnect.copy(enabled = true), 500)
            dao.saveFaq(sampleFaq.copy(id = "new-session", accountId = "999"))
            cleanup.clear(sampleConfig.channel, "disconnect-last")
            assertTrue(dao.config(sampleConfig.channel, "999")!!.enabled)
            assertEquals(listOf("new-session"), dao.faqs().first().map { it.id })
            assertEquals(AutoReplyOutcome.UNKNOWN, dao.history().first().single().outcome)
        } finally { db.close() }
    }

    @Test fun defaultOffAndConfigurationPersistsAcrossReopen() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "auto-reply-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var db = open()
        try {
            assertNull(RoomAutoReplyStore(db.autoReplyDao()).config(ChannelType.FACEBOOK, "123"))
            assertFalse(AutoReplyConfig(ChannelType.FACEBOOK, "123").enabled)
            RoomAutoReplyStore(db.autoReplyDao()).saveConfig(sampleConfig.copy(revision = 0), 100)
            db.close()
            db = open()
            val saved = RoomAutoReplyStore(db.autoReplyDao()).config(ChannelType.FACEBOOK, "123")!!
            assertTrue(saved.enabled)
            assertEquals(100, saved.enabledSinceMillis)
            assertEquals("vi", saved.language)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun concurrentClaimsAndRestartCannotReserveSameCommentTwice() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "auto-reply-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var db = open()
        try {
            val dao = RoomAutoReplyStore(db.autoReplyDao())
            dao.saveConfig(sampleConfig.copy(revision = 0), 100)
            val config = dao.config(ChannelType.FACEBOOK, "123")!!
            val claims = (1..8).map { async { dao.claim(config, sampleComment, 200) } }.awaitAll()
            assertEquals(1, claims.count { it })
            assertTrue(dao.beginSend(config, sampleComment))
            assertFalse(dao.beginSend(config, sampleComment))
            db.close()
            db = open()
            assertFalse(RoomAutoReplyStore(db.autoReplyDao()).claim(config, sampleComment, 300))
            assertEquals(AutoReplyOutcome.UNKNOWN, RoomAutoReplyStore(db.autoReplyDao()).history().first().single().outcome)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun disablingOrFaqChangeInvalidatesPreparedWork() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = RoomAutoReplyStore(db.autoReplyDao())
            dao.saveConfig(sampleConfig.copy(revision = 0), 100)
            val config = dao.config(ChannelType.FACEBOOK, "123")!!
            assertTrue(dao.claim(config, sampleComment, 200))
            dao.saveConfig(config.copy(enabled = false), 250)
            assertFalse(dao.beginSend(config, sampleComment))
            dao.saveConfig(dao.config(ChannelType.FACEBOOK, "123")!!.copy(enabled = true), 300)
            val updated = dao.config(ChannelType.FACEBOOK, "123")!!
            val other = sampleComment.copy(id = "8")
            assertTrue(dao.claim(updated, other, 400))
            dao.saveFaq(sampleFaq)
            assertFalse(dao.beginSend(updated, other))
            assertEquals(listOf(sampleFaq), dao.faqs().first())
            dao.deleteFaq(sampleFaq)
            assertTrue(dao.faqs().first().isEmpty())
        } finally { db.close() }
    }

    @Test fun decisionsStoreOnlyIdentifiersAndReasons() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = RoomAutoReplyStore(db.autoReplyDao())
            dao.saveConfig(sampleConfig.copy(revision = 0), 100)
            val config = dao.config(ChannelType.FACEBOOK, "123")!!
            dao.claim(config, sampleComment, 200)
            dao.finish(sampleComment, AutoReplyOutcome.REVIEW, AutoReplyReason.PERSONAL_DATA, 300)
            val row = dao.history().first().single()
            assertFalse(row.toString().contains(sampleComment.text))
            assertEquals(AutoReplyReason.PERSONAL_DATA, row.reason)
        } finally { db.close() }
    }

    @Test fun manualAttemptCancelsPreparedAutoSendAndSurvivesResync() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = RoomAutoReplyStore(db.autoReplyDao())
            dao.saveConfig(sampleConfig.copy(revision = 0), 100)
            val config = dao.config(ChannelType.FACEBOOK, "123")!!
            assertTrue(dao.claim(config, sampleComment, 200))
            dao.manualAttempt(sampleComment, "123", 250)
            assertFalse(dao.beginSend(config, sampleComment))
            assertFalse(dao.claim(config, sampleComment, 300))
            assertEquals(AutoReplyReason.DELIVERY_UNKNOWN, dao.history().first().single().reason)
        } finally { db.close() }
    }
}
