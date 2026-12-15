package com.lttbdd.socialagent.data.analytics

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.social.SocialChannelClient
import com.lttbdd.socialagent.data.fake.FakeSocialChannelClient
import com.lttbdd.socialagent.data.social.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PostMetricsRepositoryTest {
    private val reading = PostMetricReading(ChannelType.FACEBOOK, "7_42", 1, 2, 3, null, 1234)
    private fun repository(store: MetricsTestStore, type: ChannelType = ChannelType.FACEBOOK, response: suspend () -> com.lttbdd.socialagent.core.model.PostMetrics): PostMetricsSource {
        val client = object : SocialChannelClient by FakeSocialChannelClient(type) {
            override suspend fun fetchMetrics(remotePostId: String) = response()
        }
        return PostMetricsRepository(store.posts, store.metrics, setOf(client), store.destinations)
    }

    @Test fun completeSnapshotFeedsExistingDaoAndCache() = runTest {
        val store = MetricsTestStore(); val post = store.prepare()
        val sut = repository(store) { reading.toCompatibleSnapshot()!! }
        assertEquals(reading, sut.refresh(post.id).reading)
        assertEquals(1, store.snapshots.size)
        assertEquals(reading, sut.cached(post.id).reading)
    }

    @Test fun partialResponseDoesNotOverwriteCompleteRoomData() = runTest {
        val store = MetricsTestStore(); val post = store.prepare()
        store.snapshots += reading.toCompatibleSnapshot()!!.let { com.lttbdd.socialagent.core.database.entity.MetricsSnapshotEntity(
            channel = it.channel, remotePostId = it.remotePostId, likes = it.likes, comments = it.comments, shares = it.shares,
            impressions = it.impressions, capturedAtMillis = it.capturedAtMillis,
        ) }
        val partial = reading.copy(shares = null)
        val sut = repository(store) { throw IncompletePostMetrics(partial) }
        assertEquals(partial, sut.refresh(post.id).reading)
        assertEquals(1, store.snapshots.size)
        assertEquals(reading, sut.cached(post.id).reading)
    }

    @Test fun invalidOrFailedRefreshDoesNotWriteZero() = runTest {
        val store = MetricsTestStore(); val post = store.prepare()
        for (response in listOf<suspend () -> com.lttbdd.socialagent.core.model.PostMetrics>(
            { reading.toCompatibleSnapshot()!!.copy(remotePostId = "other") },
            { throw MetricsException(MetricsFailure.PERMISSION) },
        )) {
            try { repository(store, response = response).refresh(post.id); fail("Expected failure") } catch (_: MetricsException) { }
        }
        assertTrue(store.snapshots.isEmpty())
    }

    @Test fun signedOrganizationLikesRemainVisibleWithoutEnteringLegacyCache() = runTest {
        val store = MetricsTestStore(); val post = store.prepareBoundLinkedIn("urn:li:organization:7")
        val adjusted = reading.copy(channel = ChannelType.LINKEDIN, remotePostId = post.remotePostId!!,
            interactions = -1, impressions = 100, interactionKind = InteractionKind.LIKES, scope = MetricsScope.ORGANIC_ROLLING_YEAR)
        val page = repository(store, ChannelType.LINKEDIN) { throw IncompletePostMetrics(adjusted) }.refresh(post.id)
        assertEquals(adjusted, page.reading)
        assertEquals(-1L, page.reading!!.interactions)
        assertNull(page.reading.engagementPercent)
        assertTrue(store.snapshots.isEmpty())
    }

    @Test fun negativeCountersOutsideOrganizationLikeAdjustmentRemainInvalid() = runTest {
        for (owner in listOf("urn:li:organization:7", "member")) {
            val store = MetricsTestStore(); val post = store.prepareBoundLinkedIn(owner)
            val adjusted = reading.copy(channel = ChannelType.LINKEDIN, remotePostId = post.remotePostId!!,
                interactions = -1, interactionKind = InteractionKind.LIKES, scope = MetricsScope.ORGANIC_ROLLING_YEAR)
            val invalid = if (owner == "member") listOf(adjusted) else listOf(
                adjusted.copy(interactionKind = InteractionKind.REACTIONS), adjusted.copy(scope = MetricsScope.LIFETIME),
                adjusted.copy(comments = -1), adjusted.copy(shares = -1), adjusted.copy(impressions = -1),
            )
            for (value in invalid) {
                try {
                    repository(store, ChannelType.LINKEDIN) { throw IncompletePostMetrics(value) }.refresh(post.id)
                    fail("Expected invalid counter")
                } catch (e: MetricsException) { assertEquals(MetricsFailure.INVALID_RESPONSE, e.failure) }
            }
            assertTrue(store.snapshots.isEmpty())
        }
        val store = MetricsTestStore(); val post = store.prepare()
        try {
            repository(store) { throw IncompletePostMetrics(reading.copy(interactions = -1,
                interactionKind = InteractionKind.LIKES, scope = MetricsScope.ORGANIC_ROLLING_YEAR)) }.refresh(post.id)
            fail("Expected invalid Facebook counter")
        } catch (e: MetricsException) { assertEquals(MetricsFailure.INVALID_RESPONSE, e.failure) }
        assertTrue(store.snapshots.isEmpty())
    }

}
