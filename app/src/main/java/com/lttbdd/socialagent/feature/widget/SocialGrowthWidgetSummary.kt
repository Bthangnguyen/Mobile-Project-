package com.lttbdd.socialagent.feature.widget

import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX

/**
 * Tóm tắt số liệu hiển thị trên Widget màn hình chính (F7, Issue #69).
 */
data class SocialGrowthWidgetSummary(
    val totalFollowers: Long?,
    val totalEngagement: Long,
    val trackedPostCount: Int,
    val lastUpdatedMillis: Long?,
) {
    val hasData: Boolean
        get() = totalFollowers != null || trackedPostCount > 0

    companion object {
        /**
         * Tổng hợp số liệu từ Room (`MetricsDao` + `PostDao`), loại bỏ bài Demo và giá trị âm không hợp lệ.
         */
        fun fromRoom(
            posts: List<PostEntity>,
            latestMetrics: List<MetricsSnapshotEntity>,
            latestFollowers: List<FollowerSnapshotEntity>,
        ): SocialGrowthWidgetSummary {
            val realPostKeys = posts
                .asSequence()
                .filter {
                    it.status == PostStatus.PUBLISHED &&
                        !it.remotePostId.isNullOrBlank() &&
                        !it.idempotencyKey.startsWith(DEMO_PUBLISH_KEY_PREFIX)
                }
                .map { it.channel to requireNotNull(it.remotePostId) }
                .toSet()

            val validMetrics = latestMetrics.filter { snapshot ->
                (snapshot.channel to snapshot.remotePostId) in realPostKeys &&
                    snapshot.likes >= 0 &&
                    snapshot.comments >= 0 &&
                    snapshot.shares >= 0 &&
                    snapshot.capturedAtMillis >= 0L
            }

            val totalEngagement = validMetrics.sumOf {
                it.likes.toLong() + it.comments.toLong() + it.shares.toLong()
            }

            val validFollowers = latestFollowers
                .filter { it.followers >= 0 && it.capturedAtMillis >= 0L }
                .groupBy(FollowerSnapshotEntity::channel)
                .mapValues { (_, items) -> items.maxBy { it.capturedAtMillis } }
                .values

            val totalFollowers = if (validFollowers.isNotEmpty()) {
                validFollowers.sumOf { it.followers.toLong() }
            } else {
                null
            }

            val lastUpdated = listOfNotNull(
                validMetrics.maxOfOrNull { it.capturedAtMillis },
                validFollowers.maxOfOrNull { it.capturedAtMillis },
            ).maxOrNull()

            return SocialGrowthWidgetSummary(
                totalFollowers = totalFollowers,
                totalEngagement = totalEngagement,
                trackedPostCount = validMetrics.size,
                lastUpdatedMillis = lastUpdated,
            )
        }
    }
}
