package com.lttbdd.socialagent.data.comments.autoreply

import android.app.Application
import androidx.room.Room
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
    @Test fun reconciliationSurvivesReopenAndNeverReenqueuesAuto() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "review-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AutoReplyDatabase::class.java, name).build()
        var db = open()
        try {
            var dao = db.autoReplyDao()
            dao.saveConfig(sampleConfig.copy(revision = 0L), 100)
            val config = dao.config(sampleConfig.channel, "123")!!
            assertTrue(dao.claim(config, sampleComment, 200))
            assertTrue(dao.beginSend(config, sampleComment))
            val unknown = dao.decision(sampleComment.channel, sampleComment.id)!!
            assertTrue(dao.resolveDecision(unknown, false, 300))
            db.close()
            db = open()
            dao = db.autoReplyDao()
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

    @Test fun migrationFromV1DisablesLegacyOptInAndKeepsUnknownReceipt() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "auto-reply-v1-${UUID.randomUUID()}.db"
        val old = context.openOrCreateDatabase(name, 0, null)
        old.execSQL("CREATE TABLE auto_reply_config (channel TEXT NOT NULL, accountId TEXT NOT NULL, enabled INTEGER NOT NULL, enabledSinceMillis INTEGER NOT NULL, tone TEXT NOT NULL, language TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(channel,accountId))")
        old.execSQL("CREATE TABLE approved_faq (id TEXT NOT NULL PRIMARY KEY, channel TEXT NOT NULL, accountId TEXT NOT NULL, question TEXT NOT NULL, answer TEXT NOT NULL, approvedAtMillis INTEGER NOT NULL)")
        old.execSQL("CREATE TABLE auto_reply_decision (channel TEXT NOT NULL, commentId TEXT NOT NULL, accountId TEXT NOT NULL, remotePostId TEXT NOT NULL, atMillis INTEGER NOT NULL, outcome TEXT NOT NULL, reason TEXT NOT NULL, PRIMARY KEY(channel,commentId))")
        old.execSQL("INSERT INTO auto_reply_config VALUES ('FACEBOOK','123',1,100,'FRIENDLY','vi',1)")
        old.execSQL("INSERT INTO auto_reply_decision VALUES ('FACEBOOK','7','123','123_42',200,'UNKNOWN','DELIVERY_UNKNOWN')")
        old.version = 1
        old.close()
        val db = Room.databaseBuilder(context, AutoReplyDatabase::class.java, name).addMigrations(AUTO_REPLY_MIGRATION_1_2).build()
        try {
            assertFalse(db.autoReplyDao().config(ChannelType.FACEBOOK, "123")!!.enabled)
            assertEquals(AutoReplyOutcome.UNKNOWN, db.autoReplyDao().history().first().single().outcome)
            assertTrue(runCatching { db.autoReplyDao().manualAttempt(sampleComment, "123", 300) }.isFailure)
            db.autoReplyDao().clearAccount(ChannelType.FACEBOOK, "123", "disconnect")
            assertFalse(db.autoReplyDao().config(ChannelType.FACEBOOK, "123")!!.enabled)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun accountCleanupDisablesOnlyTargetAndChannelCleanupPreservesDedupe() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, AutoReplyDatabase::class.java).build()
        val appDb = Room.inMemoryDatabaseBuilder(context, com.lttbdd.socialagent.core.database.AppDatabase::class.java).build()
        try {
            val dao = db.autoReplyDao()
            dao.saveConfig(sampleConfig.copy(revision = 0L), 100)
            dao.saveConfig(sampleConfig.copy(accountId = "999", revision = 0L), 100)
            dao.saveFaq(sampleFaq)
            dao.saveFaq(sampleFaq.copy(id = "other", accountId = "999"))
            val old = dao.config(sampleConfig.channel, "123")!!
            assertTrue(dao.claim(old, sampleComment, 200))
            assertTrue(dao.beginSend(old, sampleComment))
            val cleanup = com.lttbdd.socialagent.data.repository.LocalChannelDataCleanup(appDb, autoReplies = dao)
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
        } finally { db.close(); appDb.close() }
    }

    @Test fun defaultOffAndConfigurationPersistsAcrossReopen() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "auto-reply-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AutoReplyDatabase::class.java, name).build()
        var db = open()
        try {
            assertNull(db.autoReplyDao().config(ChannelType.FACEBOOK, "123"))
            assertFalse(AutoReplyConfig(ChannelType.FACEBOOK, "123").enabled)
            db.autoReplyDao().saveConfig(sampleConfig.copy(revision = 0), 100)
            db.close()
            db = open()
            val saved = db.autoReplyDao().config(ChannelType.FACEBOOK, "123")!!
            assertTrue(saved.enabled)
            assertEquals(100, saved.enabledSinceMillis)
            assertEquals("vi", saved.language)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun concurrentClaimsAndRestartCannotReserveSameCommentTwice() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "auto-reply-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, AutoReplyDatabase::class.java, name).build()
        var db = open()
        try {
            val dao = db.autoReplyDao()
            dao.saveConfig(sampleConfig.copy(revision = 0), 100)
            val config = dao.config(ChannelType.FACEBOOK, "123")!!
            val claims = (1..8).map { async { dao.claim(config, sampleComment, 200) } }.awaitAll()
            assertEquals(1, claims.count { it })
            assertTrue(dao.beginSend(config, sampleComment))
            assertFalse(dao.beginSend(config, sampleComment))
            db.close()
            db = open()
            assertFalse(db.autoReplyDao().claim(config, sampleComment, 300))
            assertEquals(AutoReplyOutcome.UNKNOWN, db.autoReplyDao().history().first().single().outcome)
        } finally { db.close(); context.deleteDatabase(name) }
    }

    @Test fun disablingOrFaqChangeInvalidatesPreparedWork() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AutoReplyDatabase::class.java).build()
        try {
            val dao = db.autoReplyDao()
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
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AutoReplyDatabase::class.java).build()
        try {
            val dao = db.autoReplyDao()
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
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AutoReplyDatabase::class.java).build()
        try {
            val dao = db.autoReplyDao()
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
