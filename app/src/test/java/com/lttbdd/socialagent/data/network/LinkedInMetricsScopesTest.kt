package com.lttbdd.socialagent.data.network

import org.junit.Assert.*
import org.junit.Test

class LinkedInMetricsScopesTest {
    @Test fun defaultOAuthDoesNotRequestRestrictedAnalyticsScopes() {
        assertFalse(LinkedInBffAuth.authorizationUrl("fake-client", "https://bff.example.com", "fake-state").contains("postAnalytics"))
    }

    @Test fun explicitlyConfiguredAnalyticsScopesReachOAuthWithoutChangingProviderCallback() {
        val url = LinkedInBffAuth.authorizationUrl("fake-client", "https://bff.example.com", "fake-state", metricsScopes = "r_member_postAnalytics,rw_organization_admin")
        assertTrue(url.contains("r_member_postAnalytics"))
        assertTrue(url.contains("rw_organization_admin"))
        assertTrue(url.contains("redirect_uri=https%3A%2F%2Fbff.example.com%2Fauth%2Flinkedin%2Fcallback"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unknownAnalyticsScopesAreRejected() {
        LinkedInBffAuth.requestedScope("", "unapproved_scope")
    }

    @Test fun reconnectRequiresConfiguredScopeForCorrectActor() {
        assertFalse(LinkedInBffAuth.needsMetricsReconnect("member", "w_member_social", ""))
        assertTrue(LinkedInBffAuth.needsMetricsReconnect("member", "w_member_social", "r_member_postAnalytics"))
        assertFalse(LinkedInBffAuth.needsMetricsReconnect("member", "r_member_postAnalytics", "r_member_postAnalytics"))
        assertFalse(LinkedInBffAuth.needsMetricsReconnect("member", "", "rw_organization_admin"))
        assertTrue(LinkedInBffAuth.needsMetricsReconnect("urn:li:organization:7", "", "rw_organization_admin"))
    }
}
