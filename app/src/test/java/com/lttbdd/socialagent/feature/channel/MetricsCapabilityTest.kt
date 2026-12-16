package com.lttbdd.socialagent.feature.channel

import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.*
import org.junit.Assert.*
import org.junit.Test

class MetricsCapabilityTest {
    private fun status(account: String, scope: String) = ChannelCapabilityEvaluator.evaluateCapabilities(
        ChannelAccount(ChannelType.LINKEDIN, account, "Fake", ConnectionStatus.CONNECTED, emptySet()), scope,
    ).single { it.capabilityNameRes == R.string.cap_metrics }.statusType

    @Test fun memberNeedsReadAnalyticsNotPublishOrOrganizationScopes() {
        assertEquals(CapabilityStatusType.HANDED_OFF, status("member", "w_member_social rw_organization_admin"))
        assertEquals(CapabilityStatusType.SUPPORTED, status("member", "r_member_postAnalytics"))
    }

    @Test fun organizationRequiresOrganizationAnalytics() {
        assertEquals(CapabilityStatusType.HANDED_OFF, status("urn:li:organization:7", "r_member_postAnalytics"))
        assertEquals(CapabilityStatusType.SUPPORTED, status("urn:li:organization:7", "rw_organization_admin"))
    }

    @Test fun facebookPostCountersNeedReadScopeButNotAnalyzeOrInsights() {
        val page = ChannelAccount(ChannelType.FACEBOOK, "7", "Fake Page", ConnectionStatus.CONNECTED, emptySet())
        fun metrics(scope: String) = ChannelCapabilityEvaluator.evaluateCapabilities(
            page, scope, pageTasks = listOf("CREATE_CONTENT"), isFacebookProfile = false,
        ).single { it.capabilityNameRes == R.string.cap_metrics }
        assertEquals(CapabilityStatusType.SUPPORTED, metrics("pages_read_engagement").statusType)
        assertEquals(R.string.cap_fb_metrics_ok, metrics("pages_read_engagement").captionRes)
        assertEquals(CapabilityStatusType.REQUIRES_PERMISSION, metrics("read_insights pages_manage_posts").statusType)
    }

}
