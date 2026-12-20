package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

class PostMetricReadingTest {
    private fun reading(a: Long? = 1, b: Long? = 2, c: Long? = 3, impressions: Long? = 100) =
        PostMetricReading(ChannelType.LINKEDIN, "urn:li:share:42", a, b, c, impressions, 1234)

    @Test fun explicitZeroIsData() {
        assertEquals(BigDecimal("0.00"), reading(0, 0, 0).engagementPercent)
        assertNotNull(reading(0, 0, 0).toCompatibleSnapshot())
    }

    @Test fun missingCountersAreNeverConvertedToZero() {
        listOf(reading(null), reading(b = null), reading(c = null)).forEach {
            assertNull(it.engagementPercent)
            assertNull(it.toCompatibleSnapshot())
        }
    }

    @Test fun noRatioWithoutPositiveImpressions() {
        assertNull(reading(impressions = null).engagementPercent)
        assertNull(reading(impressions = 0).engagementPercent)
        assertNotNull(reading(impressions = null).toCompatibleSnapshot())
    }

    @Test fun ratioIsRoundedAndNotCapped() {
        assertEquals(BigDecimal("33.33"), reading(1, 0, 0, 3).engagementPercent)
        assertEquals(BigDecimal("250.00"), reading(3, 1, 1, 2).engagementPercent)
    }

    @Test fun largeCountsDoNotOverflowOrEnterLegacySnapshots() {
        val intMax = Int.MAX_VALUE.toLong()
        assertEquals(BigDecimal("300.00"), reading(intMax, intMax, intMax, intMax).engagementPercent)
        assertNull(reading(intMax, 1, 0).toCompatibleSnapshot())
        val huge = reading(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        assertEquals(BigDecimal("300.00"), huge.engagementPercent)
        assertNull(huge.toCompatibleSnapshot())
    }

    @Test fun snapshotsPreserveIdentityAndTimestamp() {
        val value = reading()
        assertEquals(value, PostMetricReading.fromSnapshot(value.toCompatibleSnapshot()!!))
    }

    @Test fun differentStatisticalScopeIsNotMixedInRoom() {
        assertNull(reading().copy(scope = MetricsScope.ORGANIC_ROLLING_YEAR).toCompatibleSnapshot())
        assertNull(reading().copy(interactionKind = InteractionKind.LIKES).toCompatibleSnapshot())
    }

    @Test fun incompletePostIsNotMistakenForUnsupportedChannel() {
        val error: Exception = IncompletePostMetrics(reading(null))
        assertFalse(error is UnsupportedOperationException)
        assertEquals("metrics_incomplete", IncompletePostMetrics(reading()).message)
    }

    @Test fun signedAdjustmentAppliesOnlyToLinkedInOrganicLikesAndDoesNotCalculateRate() {
        val value = reading(-1).copy(interactionKind = InteractionKind.LIKES, scope = MetricsScope.ORGANIC_ROLLING_YEAR)
        assertTrue(value.hasOrganicLikeAdjustment)
        assertEquals(-1L, value.interactions)
        assertNull(value.engagementPercent)
        assertNull(value.toCompatibleSnapshot())
        assertFalse(value.copy(channel = ChannelType.FACEBOOK).hasOrganicLikeAdjustment)
        assertFalse(value.copy(interactionKind = InteractionKind.REACTIONS).hasOrganicLikeAdjustment)
        assertFalse(value.copy(scope = MetricsScope.LIFETIME).hasOrganicLikeAdjustment)
        assertFalse(value.copy(interactions = 0).hasOrganicLikeAdjustment)
    }

}
