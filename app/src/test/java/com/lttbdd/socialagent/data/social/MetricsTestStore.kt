package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.model.OAuthToken
import java.lang.reflect.Proxy
import java.security.MessageDigest

/** Fake điều khiển được, không mở Room hoặc gọi API. Các hàm ngoài luồng cần test bị từ chối. */
internal class MetricsTestStore {
    var rows = emptyList<PostEntity>()
    val snapshots = mutableListOf<MetricsSnapshotEntity>()
    var accounts = listOf("7" to OAuthToken("fake-token", null, "pages_manage_posts pages_read_engagement", isFacebookProfile = false))
    val destinations = PublishDestinations(PublishingAccounts { accounts })
    val posts: PostDao = fake(PostDao::class.java) { name, args -> when (name) {
        "getById" -> rows.singleOrNull { it.id == args[0] }
        "getByStatus" -> rows.filter { it.status in args[0] as List<*> }
        else -> error("Unexpected PostDao method")
    } }
    val metrics: MetricsDao = fake(MetricsDao::class.java) { name, args -> when (name) {
        "getLatest" -> snapshots.filter { it.channel == args[0] && it.remotePostId == args[1] }.maxByOrNull { it.capturedAtMillis }
        "insert" -> { snapshots += args[0] as MetricsSnapshotEntity; Unit }
        else -> error("Unexpected MetricsDao method")
    } }

    suspend fun prepare(): PostEntity {
        val key = destinations.newKey(ChannelType.FACEBOOK)!!
        val post = PostEntity("local-42", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, key,
            "7_42", null, null, 1, 100, 100)
        rows = listOf(post)
        return post
    }

    private fun <T : Any> fake(type: Class<T>, invoke: (String, Array<out Any?>) -> Any?): T = requireNotNull(type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> invoke(method.name, args.orEmpty()) },
    ))

    /** Mô phỏng bài đã lưu với actor LinkedIn được gắn đích; không giả lập luồng kết nối Organization. */
    fun prepareBoundLinkedIn(owner: String): PostEntity {
        accounts = listOf(owner to OAuthToken("fake-token", null, "rw_organization_admin r_member_postAnalytics"))
        val nonce = "fixture-nonce"
        val fingerprint = MessageDigest.getInstance("SHA-256").digest("LINKEDIN:$nonce:$owner".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val post = PostEntity("local-42", null, ChannelType.LINKEDIN, PostStatus.PUBLISHED,
            "v1:$nonce:$fingerprint", "urn:li:share:42", null, null, 1, 100, 100)
        rows = listOf(post)
        return post
    }

}
