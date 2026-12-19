package com.lttbdd.socialagent.data.social

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Draft
import com.lttbdd.socialagent.core.model.PublishResult
import com.lttbdd.socialagent.core.model.ReconcileResult
import com.lttbdd.socialagent.data.publishing.PublishReceiptMaintenance
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** Dùng IOException để queue chuyển sang chờ xác nhận, giữ nguyên dấu attempt trong journal. */
internal class PublishOutcomeUnknownException : IOException("Kết quả POST chưa rõ; không gửi lại cùng khóa.")

/** Chỉ lưu ID/link bài, URN ảnh và hash bản nháp; không chứa token hay nội dung bản nháp. */
@Serializable
internal data class PublishReceipt(
    val remotePostId: String? = null,
    val url: String? = null,
    val imageUrn: String? = null,
    val outcomeUnknown: Boolean = false,
    val draftFingerprint: String? = null,
)

internal interface PublishReceiptStore {
    suspend fun read(key: String): PublishReceipt?
    suspend fun write(key: String, receipt: PublishReceipt)
    suspend fun remove(keys: List<String>)
}

internal class MemoryPublishReceiptStore : PublishReceiptStore {
    private val receipts = ConcurrentHashMap<String, PublishReceipt>()
    override suspend fun read(key: String): PublishReceipt? = receipts[key]
    override suspend fun write(key: String, receipt: PublishReceipt) { receipts[key] = receipt }
    override suspend fun remove(keys: List<String>) { keys.forEach(receipts::remove) }
}

private val Context.publishReceipts: DataStore<Preferences> by preferencesDataStore(name = "publish_receipts")

/** Kho hỏng/không đọc được phải báo lỗi, không thay bằng kho rỗng rồi gửi POST lần nữa. */
internal class DataStorePublishReceiptStore(private val dataStore: DataStore<Preferences>) : PublishReceiptStore {
    constructor(context: Context) : this(context.publishReceipts)

    override suspend fun read(key: String): PublishReceipt? = dataStore.data.first()[stringPreferencesKey(key)]
        ?.let { Json.decodeFromString<PublishReceipt>(it) }

    override suspend fun write(key: String, receipt: PublishReceipt) {
        dataStore.edit { it[stringPreferencesKey(key)] = Json.encodeToString(receipt) }
    }

    override suspend fun remove(keys: List<String>) {
        dataStore.edit { prefs -> keys.forEach { prefs.remove(stringPreferencesKey(it)) } }
    }
}

/**
 * Tuần tự hóa đọc → gọi API → ghi kết quả, kể cả hai caller cùng khóa. Hilt dùng một journal
 * cho cả hai client. Kết quả được ghi bền trước khi trả Success để dùng lại sau khi app khởi động lại.
 * Nếu tiến trình chết giữa phản hồi và ghi kho, Room vẫn giữ PUBLISHING và yêu cầu kiểm tra thủ công.
 */
internal class PublishJournal(private val store: PublishReceiptStore = MemoryPublishReceiptStore()) : PublishReceiptMaintenance {
    private val mutex = Mutex()
    private val completed = ConcurrentHashMap<String, PublishResult.Success>()

    private fun storageKey(type: ChannelType, key: String): String = MessageDigest.getInstance("SHA-256")
        .digest("${type.name}:$key".toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    override suspend fun requeueConfirmed(
        channel: ChannelType,
        key: String,
        transaction: suspend (releaseAttempt: suspend () -> Unit) -> Boolean,
    ): Boolean = mutex.withLock {
        val id = storageKey(channel, key)
        transaction {
            val receipt = store.read(id)
            if (receipt?.outcomeUnknown == true && receipt.remotePostId == null && !completed.containsKey(id)) {
                store.write(id, receipt.copy(outcomeUnknown = false))
            }
        }
    }

    override suspend fun forget(channel: ChannelType, keys: List<String>) {
        // Room chỉ chọn bài hết bảo vệ và khóa việc claim cho tới khi dọn xong.
        val ids = keys.map { storageKey(channel, it) }
        store.remove(ids)
        ids.forEach(completed::remove)
    }

    suspend fun publish(
        type: ChannelType,
        key: String,
        draft: Draft? = null,
        send: suspend Session.() -> PublishResult,
    ): PublishResult = mutex.withLock {
        val storageKey = storageKey(type, key)
        completed[storageKey]?.let { return@withLock it }
        val receipt = readPublishDestination { store.read(storageKey) }
            .getOrElse { return@withLock PublishResult.RetryableError(DESTINATION_STORAGE_ERROR) }
            ?: PublishReceipt()
        receipt.remotePostId?.let { return@withLock PublishResult.Success(it, checkNotNull(receipt.url)) }
        if (receipt.outcomeUnknown) throw PublishOutcomeUnknownException()
        val fingerprint = draft?.publishFingerprint()
        if (receipt.draftFingerprint != null && fingerprint != null && receipt.draftFingerprint != fingerprint) {
            throw PublishOutcomeUnknownException()
        }
        val session = Session(storageKey, receipt.copy(draftFingerprint = fingerprint ?: receipt.draftFingerprint))
        val result = session.send()
        if (result is PublishResult.Success) {
            // Giữ bản RAM cả khi ghi đĩa thất bại; hàng đợi vẫn nhận lỗi để chuyển sang chờ xác nhận.
            completed[storageKey] = result
            withContext(NonCancellable) {
                store.write(storageKey, PublishReceipt(
                    result.remotePostId, result.url, imageUrn = session.imageUrn, draftFingerprint = fingerprint,
                ))
            }
        }
        result
    }

    /** Đọc bằng chứng của chính khóa; bản ghi cũ thiếu hash phải tiếp tục chờ xác nhận thủ công. */
    suspend fun receiptForReconciliation(type: ChannelType, key: String): PublishReceipt? = mutex.withLock {
        store.read(storageKey(type, key))
    }

    inner class Session internal constructor(private val key: String, private var receipt: PublishReceipt) {
        val imageUrn: String? get() = receipt.imageUrn
        /**
         * Ghi dấu trước POST; chỉ bỏ dấu khi biết chắc chưa gửi hoặc API đã từ chối tạo bài.
         * [send] phải ném [PublishOutcomeUnknownException] cho 5xx/Graph 1/2; không được đổi
         * chúng thành RetryableError rồi rơi xuống nhánh xóa dấu. Lỗi này đi thẳng tới queue.
         */
        suspend fun createPost(send: suspend () -> PublishResult): PublishResult {
            save(receipt.copy(outcomeUnknown = true))
            val result = try {
                send()
            } catch (e: UnknownHostException) {
                save(receipt.copy(outcomeUnknown = false))
                throw e
            } catch (e: ConnectException) {
                save(receipt.copy(outcomeUnknown = false))
                throw e
            } catch (e: SSLHandshakeException) {
                save(receipt.copy(outcomeUnknown = false))
                throw e
            }
            when (result) {
                // Success do journal ghi nguyên tử cùng remotePostId, không mở cửa gửi lại giữa hai lần ghi.
                is PublishResult.Success -> Unit
                // Chỉ các phản hồi từ chối xác định (429, lỗi quyền/nội dung...) mới tới đây.
                // 5xx/Graph 1/2 ném exception ở mapper nên giữ outcomeUnknown = true.
                is PublishResult.PermanentError, is PublishResult.RetryableError ->
                    save(receipt.copy(outcomeUnknown = false))
            }
            return result
        }

        private suspend fun save(value: PublishReceipt) {
            withContext(NonCancellable) { store.write(key, value) }
            receipt = value
        }

        suspend fun rememberImage(urn: String) {
            save(receipt.copy(imageUrn = urn))
        }
    }
}

/** Ưu tiên bằng chứng POST thành công đã lưu; null mới cho phép đọc feed. */
internal fun PublishReceipt.successForReconciliation(type: ChannelType): ReconcileResult? {
    if (remotePostId == null && url == null) return null
    if (outcomeUnknown || remotePostId.isNullOrBlank() || url.isNullOrBlank()) {
        return ReconcileResult.Unavailable("context_unverifiable")
    }
    val valid = when (type) {
        ChannelType.FACEBOOK -> remotePostId.matches(Regex("[0-9]+_[0-9]+")) &&
            url in setOf(
                "https://www.facebook.com/$remotePostId",
                "https://www.facebook.com/permalink.php?story_fbid=${remotePostId.substringAfter('_')}&id=${remotePostId.substringBefore('_')}",
            )
        ChannelType.LINKEDIN -> remotePostId.matches(Regex("urn:li:(share|ugcPost):[0-9]+")) &&
            url == "https://www.linkedin.com/feed/update/$remotePostId/"
    }
    return if (valid) ReconcileResult.Found(remotePostId, url)
    else ReconcileResult.Unavailable("context_unverifiable")
}
