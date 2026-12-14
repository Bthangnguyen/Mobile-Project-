package com.lttbdd.socialagent.data.network

/** F6 hiện chỉ hỗ trợ actor Member được lưu từ userinfo.sub; Organization cần luồng kết nối riêng. */
object LinkedInCommentPermissions {
    val readScopes: Set<String> = setOf("r_member_social_feed")
    val writeScopes: Set<String> = setOf("w_member_social_feed")

    fun parse(raw: String?): Set<String> = raw.orEmpty().split(Regex("[,\\s]+"))
        .filter(String::isNotBlank).toSet()

    fun memberActor(accountId: String): String? = accountId.removePrefix("urn:li:person:")
        .takeIf(MEMBER_ID::matches)?.let { "urn:li:person:$it" }

    fun isMemberAccount(accountId: String): Boolean = memberActor(accountId) != null

    fun requiredReadScope(accountId: String): String {
        require(isMemberAccount(accountId)) { "LinkedIn comment API currently supports Member accounts only" }
        return "r_member_social_feed"
    }

    fun requiredReplyScopes(accountId: String): Set<String> =
        setOf(requiredReadScope(accountId), "w_member_social_feed")

    fun canRead(accountId: String, granted: String?): Boolean =
        isMemberAccount(accountId) && requiredReadScope(accountId) in parse(granted)

    fun canReply(accountId: String, granted: String?): Boolean =
        isMemberAccount(accountId) && parse(granted).containsAll(requiredReplyScopes(accountId))

    /** Chỉ share/ugcPost được dùng để đọc Posts API; không tự suy diễn từ Activity URN. */
    fun isRootPostUrn(value: String): Boolean = ROOT_POST.matches(value)

    private val MEMBER_ID = Regex("[A-Za-z0-9_-]+")
    private val ROOT_POST = Regex("urn:li:(?:share|ugcPost):[0-9]+")
}
