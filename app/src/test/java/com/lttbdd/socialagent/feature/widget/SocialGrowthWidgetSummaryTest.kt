package com.lttbdd.socialagent.feature.widget

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.core.database.entity.FollowerSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity
import com.lttbdd.socialagent.core.database.entity.PostEntity
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import com.lttbdd.socialagent.data.demo.DEMO_PUBLISH_KEY_PREFIX
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SocialGrowthWidgetSummaryTest {

    @Test
    fun `fromRoom sums real published posts and followers while excluding demo posts`() {
        val posts = listOf(
            PostEntity("p1", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "v1:fb", "123_1", null, null, 0, 100L, 200L),
            PostEntity("p2", null, ChannelType.LINKEDIN, PostStatus.PUBLISHED, "v1:li", "urn:li:share:1", null, null, 0, 100L, 200L),
            PostEntity("p3", null, ChannelType.FACEBOOK, PostStatus.PUBLISHED, "${DEMO_PUBLISH_KEY_PREFIX}1", "demo-1", null, null, 0, 100L, 200L),
        )
        val metrics = listOf(
            MetricsSnapshotEntity(1, ChannelType.FACEBOOK, "123_1", 10, 5, 2, 100, 1_000L),
            MetricsSnapshotEntity(2, ChannelType.LINKEDIN, "urn:li:share:1", 20, 3, 1, 200, 2_000L),
            MetricsSnapshotEntity(3, ChannelType.FACEBOOK, "demo-1", 999, 99, 99, 1_000, 3_000L),
        )
        val followers = listOf(
            FollowerSnapshotEntity(1, ChannelType.FACEBOOK, 1_200, 1_500L),
            FollowerSnapshotEntity(2, ChannelType.LINKEDIN, 800, 2_500L),
        )

        val summary = SocialGrowthWidgetSummary.fromRoom(posts, metrics, followers)

        assertTrue(summary.hasData)
        assertEquals(2_000L, summary.totalFollowers)
        assertEquals(41L, summary.totalEngagement)
        assertEquals(2, summary.trackedPostCount)
        assertEquals(2_500L, summary.lastUpdatedMillis)
    }

    @Test
    fun `fromRoom returns empty summary when no snapshots exist`() {
        val summary = SocialGrowthWidgetSummary.fromRoom(emptyList(), emptyList(), emptyList())

        assertFalse(summary.hasData)
        assertNull(summary.totalFollowers)
        assertEquals(0L, summary.totalEngagement)
        assertEquals(0, summary.trackedPostCount)
        assertNull(summary.lastUpdatedMillis)
    }

    @Test
    fun `buildRemoteViews renders without throwing`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val views = SocialGrowthWidgetProvider.buildRemoteViews(
            context,
            SocialGrowthWidgetSummary(totalFollowers = 1_500L, totalEngagement = 42L, trackedPostCount = 1, lastUpdatedMillis = 1_000L),
        )
        assertNotNull(views)
    }
}
