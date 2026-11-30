package com.lttbdd.socialagent.data.social

import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.model.OAuthToken
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PublishDestinationsTest {
    private val page = "123" to OAuthToken("test-page", null, isFacebookProfile = false)
    private val member = "member" to OAuthToken("test-member", null, "w_member_social")
    private val rows = mutableMapOf<Pair<ChannelType, String>, String>()
    private var pages = listOf(page)
    private var members = listOf(member)
    private val accounts = PublishingAccounts { if (it == ChannelType.FACEBOOK) pages else members }

    private fun destinations() = PublishDestinations(
        accounts,
        { channel, key -> rows[channel to key] },
        { channel, key, accountId -> rows[channel to key] = accountId },
    )

    @Test
    fun newKeysAreUuidsAndRecreatedResolverUsesOnlySavedAccountMetadata() = runTest {
        val first = destinations()
        val facebookKey = requireNotNull(first.newKey(ChannelType.FACEBOOK))
        val linkedInKey = requireNotNull(first.newKey(ChannelType.LINKEDIN))
        UUID.fromString(facebookKey)
        UUID.fromString(linkedInKey)
        assertFalse(facebookKey == linkedInKey)
        assertEquals(mapOf(
            (ChannelType.FACEBOOK to facebookKey) to page.first,
            (ChannelType.LINKEDIN to linkedInKey) to member.first,
        ), rows)

        val recreated = destinations()
        assertEquals(page, recreated.resolve(ChannelType.FACEBOOK, facebookKey))
        assertEquals(member, recreated.resolve(ChannelType.LINKEDIN, linkedInKey))
        assertNull(recreated.resolve(ChannelType.LINKEDIN, facebookKey))
        assertNull(recreated.resolve(ChannelType.FACEBOOK, linkedInKey))
    }

    @Test
    fun unboundUuidNeverGuessesTheOnlyConnectedAccount() = runTest {
        val missing = "00000000-0000-0000-0000-000000000001"
        for (channel in ChannelType.entries) assertNull(destinations().resolve(channel, missing))
        assertTrue(rows.isEmpty())
    }

    @Test
    fun legacyUuidBindingIsReadableWithoutRebinding() = runTest {
        val existing = "00000000-0000-0000-0000-000000000001"
        rows[ChannelType.LINKEDIN to existing] = member.first
        assertEquals(member, destinations().resolve(ChannelType.LINKEDIN, existing))
        assertEquals(mapOf((ChannelType.LINKEDIN to existing) to member.first), rows)
    }

    @Test
    fun absentAmbiguousAndOrganizationOnlyDestinationsDoNotCreateBindings() = runTest {
        val resolver = destinations()
        pages = emptyList()
        members = emptyList()
        for (channel in ChannelType.entries) assertNull(resolver.newKey(channel))
        pages = listOf(page, "456" to page.second)
        members = listOf(member, "other" to member.second)
        for (channel in ChannelType.entries) assertNull(resolver.newKey(channel))
        members = listOf("urn:li:organization:42" to member.second)
        assertNull(resolver.newKey(ChannelType.LINKEDIN))
        assertTrue(rows.isEmpty())
    }

    @Test
    fun additionalOrReplacedAccountsCannotPublishTheSavedKey() = runTest {
        val resolver = destinations()
        val facebookKey = requireNotNull(resolver.newKey(ChannelType.FACEBOOK))
        val linkedInKey = requireNotNull(resolver.newKey(ChannelType.LINKEDIN))
        pages = listOf(page, "456" to page.second)
        members = listOf(member, "other" to member.second)
        assertNull(resolver.resolve(ChannelType.FACEBOOK, facebookKey))
        assertNull(resolver.resolve(ChannelType.LINKEDIN, linkedInKey))
        pages = pages.drop(1)
        members = members.drop(1)
        assertNull(resolver.resolve(ChannelType.FACEBOOK, facebookKey))
        assertNull(resolver.resolve(ChannelType.LINKEDIN, linkedInKey))
        assertEquals(page.first, rows[ChannelType.FACEBOOK to facebookKey])
        assertEquals(member.first, rows[ChannelType.LINKEDIN to linkedInKey])
    }

    @Test
    fun writeFailureAndCancellationPropagateBeforeReturningAKey() = runTest {
        for (failure in listOf(IOException("Storage unavailable"), CancellationException("Cancelled"))) {
            val resolver = PublishDestinations(accounts, { _, _ -> null }, { _, _, _ -> throw failure })
            assertSame(failure, runCatching { resolver.newKey(ChannelType.LINKEDIN) }.exceptionOrNull())
        }
        assertTrue(rows.isEmpty())
    }

    @Test
    fun readFailureAndCancellationPropagateWithoutGuessingAnAccount() = runTest {
        val key = "00000000-0000-0000-0000-000000000001"
        for (failure in listOf(IOException("Storage unavailable"), CancellationException("Cancelled"))) {
            val resolver = PublishDestinations(accounts, { _, _ -> throw failure }, { _, _, _ -> error("No rebinding") })
            assertSame(failure, runCatching { resolver.resolve(ChannelType.LINKEDIN, key) }.exceptionOrNull())
        }
        assertTrue(rows.isEmpty())
    }

    @Test
    fun validLegacyV1KeysResolveWithoutWritingOrReadingUuidMetadata() = runTest {
        val resolver = PublishDestinations(accounts, { _, _ -> error("UUID lookup for a legacy key") },
            { _, _, _ -> error("Legacy keys are read-only") })
        val facebookKey = "v1:00000000-0000-0000-0000-000000000001:52cc055a3ccce7a0e37b78c2d7ca2a715137e18e6fb9f605a0947a7a146c1713"
        val linkedInKey = "v1:00000000-0000-0000-0000-000000000001:19911165c80775e68ee589e566c2030fae21a3437a41ee2b737c19e2d7456d1d"
        assertEquals(page, resolver.resolve(ChannelType.FACEBOOK, facebookKey))
        assertEquals(member, resolver.resolve(ChannelType.LINKEDIN, linkedInKey))
        assertNull(resolver.resolve(ChannelType.LINKEDIN, facebookKey))
        assertNull(resolver.resolve(ChannelType.FACEBOOK, linkedInKey))
        members = listOf("replacement" to member.second)
        assertNull(resolver.resolve(ChannelType.LINKEDIN, linkedInKey))
    }

    @Test
    fun malformedLegacyOrUuidKeysFailClosedWithoutStorageLookup() = runTest {
        val resolver = PublishDestinations(accounts, { _, _ -> error("Invalid key reached storage") },
            { _, _, _ -> error("Invalid key was rewritten") })
        for (key in listOf(
            "legacy",
            "1-1-1-1-1",
            "v1:00000000-0000-0000-0000-000000000001",
            "v1:not-a-uuid:" + "0".repeat(64),
            "v1:00000000-0000-0000-0000-000000000001:short",
            "v1:00000000-0000-0000-0000-000000000001:" + "z".repeat(64),
            "v2:00000000-0000-0000-0000-000000000001:" + "0".repeat(64),
        )) {
            assertNull(key, resolver.resolve(ChannelType.LINKEDIN, key))
        }
    }
}
