package com.lttbdd.socialagent.data.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkedInCommentPermissionsTest {
    @Test fun replyRequiresBothReadAndWriteForMemberAccount() {
        for (account in listOf("member", "urn:li:person:member")) {
            val read = "r_member_social_feed"
            val write = "w_member_social_feed"
            assertFalse(LinkedInCommentPermissions.canReply(account, read))
            assertFalse(LinkedInCommentPermissions.canReply(account, write))
            assertTrue(LinkedInCommentPermissions.canReply(account, "$read,$write"))
        }
        assertFalse(LinkedInCommentPermissions.canReply("member", "r_organization_social_feed w_organization_social_feed"))
        assertFalse(LinkedInCommentPermissions.canReply("urn:li:organization:12", "r_member_social_feed w_member_social_feed"))
    }

    @Test fun organizationIsUnsupportedEvenWithAllItsFeedScopes() {
        val scopes = "r_organization_social_feed w_organization_social_feed r_member_social_feed w_member_social_feed"
        assertFalse(LinkedInCommentPermissions.isMemberAccount("urn:li:organization:12"))
        assertFalse(LinkedInCommentPermissions.canRead("urn:li:organization:12", scopes))
        assertFalse(LinkedInCommentPermissions.canReply("urn:li:organization:12", scopes))
    }

    @Test fun subjectIdMapsOnlyToMemberActor() {
        assertEquals("urn:li:person:subject_1", LinkedInCommentPermissions.memberActor("subject_1"))
        assertEquals("urn:li:person:subject_1", LinkedInCommentPermissions.memberActor("urn:li:person:subject_1"))
        assertNull(LinkedInCommentPermissions.memberActor("urn:li:organization:12"))
        assertNull(LinkedInCommentPermissions.memberActor(""))
    }

    @Test fun defaultMemberPublishingScopeDoesNotGrantCommentReadOrReply() {
        assertFalse(LinkedInCommentPermissions.canRead("member", "openid profile w_member_social"))
        assertFalse(LinkedInCommentPermissions.canReply("member", "openid profile w_member_social"))
        assertFalse(LinkedInCommentPermissions.canReply("member", null))
    }

    @Test fun activityAndAlreadyEncodedUrnsAreNotPostsApiRoots() {
        assertTrue(LinkedInCommentPermissions.isRootPostUrn("urn:li:share:42"))
        assertTrue(LinkedInCommentPermissions.isRootPostUrn("urn:li:ugcPost:42"))
        assertFalse(LinkedInCommentPermissions.isRootPostUrn("urn:li:activity:42"))
        assertFalse(LinkedInCommentPermissions.isRootPostUrn("urn%3Ali%3Ashare%3A42"))
    }
}
