package com.lttbdd.socialagent.core.database

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.LlmUsageEntity
import com.lttbdd.socialagent.core.database.entity.PostTopicEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.LlmProvider
import com.lttbdd.socialagent.core.model.LlmTask
import com.lttbdd.socialagent.data.comments.autoreply.AutoReplyConfig
import com.lttbdd.socialagent.data.comments.autoreply.RoomAutoReplyStore
import java.io.File
import kotlinx.coroutines.flow.first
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

/**
 * Dựng DB cũ đúng theo `app/schemas/.../<version>.json` rồi mở bằng Room hiện tại (version 8).
 * Dữ liệu cũ phải còn nguyên; hai biến thể schema version 6 đều phải nâng cấp được.
 * Chuỗi 1 → mới nhất đã được [PostRetryAfterMigrationTest] chạy qua vì test đó mở DB version 1 bằng Room hiện tại.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppDatabaseMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "migration-test.db"
    private var room: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(name)
    }

    @After
    fun tearDown() {
        room?.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `migrating from version 3 keeps existing data and adds usage table`() = runTest {
        createDatabase(version = 3)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
            .also { room = it }

        db.openHelper.writableDatabase.query("SELECT text, revision FROM drafts WHERE id = 'd1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Bản nháp trước khi nâng cấp", cursor.getString(0))
            assertEquals(3, cursor.getInt(1))
        }
        assertEquals("op-1", db.channelCleanupDao().getCompletedOperation(ChannelType.FACEBOOK))
        assertEquals(8, db.openHelper.writableDatabase.version)

        val usage = LlmUsageEntity(
            id = "u1",
            occurredAtMillis = 1_000,
            provider = LlmProvider.GEMINI,
            model = "gemini-2.5-flash",
            task = LlmTask.WRITE_POST,
            inputTokens = 10,
            outputTokens = 5,
            costMicros = null,
            pricingVersion = null,
        )
        db.llmUsageDao().insert(usage)
        assertEquals(listOf(usage), db.llmUsageDao().observeBetween(0, 2_000).first())
    }

    @Test
    fun `migrating from version 5 preserves data and adds auto reply and follower storage`() = runTest {
        createDatabase(version = 5)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
            .also { room = it }
        val store = RoomAutoReplyStore(db.autoReplyDao())
        assertTrue(store.configs().first().isEmpty())
        assertTrue(store.faqs().first().isEmpty())
        assertTrue(store.history().first().isEmpty())
        assertNull(store.config(ChannelType.FACEBOOK, "123"))
        db.openHelper.writableDatabase.query("SELECT text FROM drafts WHERE id = 'd1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Bản nháp trước khi nâng cấp", cursor.getString(0))
        }
        assertEquals("op-1", db.channelCleanupDao().getCompletedOperation(ChannelType.FACEBOOK))
        val config = AutoReplyConfig(ChannelType.FACEBOOK, "123")
        store.saveConfig(config, 100)
        assertFalse(store.config(ChannelType.FACEBOOK, "123")!!.enabled)
        store.clearAccount(ChannelType.FACEBOOK, "123", "disconnect-after-migration")
        assertEquals(8, db.openHelper.writableDatabase.version)
        val followers = FollowerSnapshotEntity(
            id = 1,
            channel = ChannelType.LINKEDIN,
            followers = 42,
            capturedAtMillis = 1_000,
        )
        db.metricsDao().insertFollowers(followers)
        assertEquals(listOf(followers), db.metricsDao().observeFollowerHistory(ChannelType.LINKEDIN).first())
    }

    @Test
    fun `migrating from main version 6 keeps followers and adds auto reply storage`() = runTest {
        createDatabase(version = 5)
        val file = context.getDatabasePath(name)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `follower_snapshots` " +
                    "(`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `channel` TEXT NOT NULL, " +
                    "`followers` INTEGER NOT NULL, `capturedAtMillis` INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_follower_snapshots_channel_capturedAtMillis` " +
                    "ON `follower_snapshots` (`channel`, `capturedAtMillis`)",
            )
            db.execSQL(
                "INSERT INTO follower_snapshots (channel, followers, capturedAtMillis) " +
                    "VALUES ('LINKEDIN', 42, 1000)",
            )
            db.execSQL(
                "UPDATE room_master_table SET identity_hash = '86b0deba72b47ac1809ac0e50cf509c4' WHERE id = 42",
            )
            db.version = 6
        }

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
            .also { room = it }
        val store = RoomAutoReplyStore(db.autoReplyDao())

        assertEquals(8, db.openHelper.writableDatabase.version)
        assertEquals(
            listOf(
                FollowerSnapshotEntity(
                    id = 1,
                    channel = ChannelType.LINKEDIN,
                    followers = 42,
                    capturedAtMillis = 1_000,
                ),
            ),
            db.metricsDao().observeFollowerHistory(ChannelType.LINKEDIN).first(),
        )
        assertTrue(store.configs().first().isEmpty())
        assertTrue(store.faqs().first().isEmpty())
        assertTrue(store.history().first().isEmpty())
    }

    @Test
    fun `migrating from version 7 keeps data and adds an empty post topics table`() = runTest {
        createDatabase(version = 7)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
            .also { room = it }

        assertEquals(8, db.openHelper.writableDatabase.version)
        assertEquals("Bản nháp trước khi nâng cấp", db.draftDao().getById("d1")?.text)
        assertEquals("op-1", db.channelCleanupDao().getCompletedOperation(ChannelType.FACEBOOK))
        val topics = db.postTopicDao()
        assertTrue(topics.observeAll().first().isEmpty())

        assertEquals(1L, topics.insertIfAbsent(PostTopicEntity(ChannelType.FACEBOOK, "r1", "Mẹo", 1)))
        // Mỗi bài chỉ gán một lần: lần gán thứ hai bị bỏ qua.
        assertEquals(-1L, topics.insertIfAbsent(PostTopicEntity(ChannelType.FACEBOOK, "r1", "Khác", 2)))
        assertEquals("Mẹo", topics.get(ChannelType.FACEBOOK, "r1")?.label)
        topics.insertIfAbsent(PostTopicEntity(ChannelType.LINKEDIN, "r1", "Mẹo", 3))
        topics.insertIfAbsent(PostTopicEntity(ChannelType.LINKEDIN, "r2", "Tuyển dụng", 4))
        assertEquals(listOf("Mẹo", "Tuyển dụng"), topics.mostUsedLabels(limit = 10))
        assertEquals(listOf("Mẹo"), topics.mostUsedLabels(limit = 1))

        topics.deleteByChannel(ChannelType.LINKEDIN)
        assertEquals(listOf("r1"), topics.observeAll().first().map { it.remotePostId })
        assertEquals(ChannelType.FACEBOOK, topics.observeAll().first().single().channel)
    }

    /** Dựng DB đúng schema [version] từ file JSON Room đã commit, kèm dữ liệu của người dùng trước khi nâng cấp. */
    private fun createDatabase(version: Int) {
        val schema = Json.parseToJsonElement(schemaFile(version).readText())
            .jsonObject.getValue("database").jsonObject
        val statements = buildList {
            schema.getValue("entities").jsonArray.forEach { element ->
                val entity = element.jsonObject
                val table = entity.getValue("tableName").jsonPrimitive.content
                add(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray?.forEach { index ->
                    add(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema.getValue("setupQueries").jsonArray.forEach { add(it.jsonPrimitive.content) }
        }
        val file = context.getDatabasePath(name).also { it.parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            statements.forEach(db::execSQL)
            db.execSQL(
                "INSERT INTO drafts (id, topicId, channel, text, imageUri, imageAltText, approved, updatedAtMillis, " +
                    "revision) VALUES ('d1', 't1', 'FACEBOOK', 'Bản nháp trước khi nâng cấp', NULL, NULL, 0, 1, 3)",
            )
            db.execSQL("INSERT INTO channel_cleanup_receipts (channel, operationId) VALUES ('FACEBOOK', 'op-1')")
            db.version = version
        }
    }

    /** Gradle chạy unit test trong thư mục module `app`, còn IDE có thể chạy từ thư mục gốc repo: thử cả hai. */
    private fun schemaFile(version: Int): File {
        val relative = "schemas/${AppDatabase::class.java.name}/$version.json"
        return listOf(File(relative), File("app", relative)).firstOrNull { it.isFile }
            ?: error("Không tìm thấy $relative (thư mục làm việc: ${File("").absolutePath})")
    }
}
