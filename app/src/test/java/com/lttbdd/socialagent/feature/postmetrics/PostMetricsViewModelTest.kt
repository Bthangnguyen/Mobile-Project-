package com.lttbdd.socialagent.feature.postmetrics

import androidx.lifecycle.SavedStateHandle
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.data.analytics.*
import com.lttbdd.socialagent.data.social.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PostMetricsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun before() { Dispatchers.setMain(dispatcher) }
    @After fun after() { Dispatchers.resetMain() }
    private val page = PostMetricsPage(MetricsPost("local", "remote", "owner"), PostMetricReading(ChannelType.FACEBOOK, "remote", 1, 2, 3, null, 1234))

    @Test fun locksBeforeLaunchingAndRetainsOldDataOnError() = runTest(dispatcher) {
        var requests = 0
        val gate = CompletableDeferred<Unit>()
        val source = object : PostMetricsSource {
            override suspend fun cached(postId: String): PostMetricsPage { assertEquals("local", postId); return page }
            override suspend fun refresh(postId: String): PostMetricsPage {
                requests++; gate.await(); throw MetricsException(MetricsFailure.NETWORK)
            }
        }
        val vm = PostMetricsViewModel(source, SavedStateHandle(mapOf("postId" to "local")))
        vm.refresh(); vm.refresh()
        assertTrue(vm.state.value.isLoading)
        runCurrent()
        assertEquals(1, requests)
        assertEquals(page, vm.state.value.page)
        gate.complete(Unit); advanceUntilIdle()
        assertFalse(vm.state.value.isLoading)
        assertEquals(page, vm.state.value.page)
        assertEquals(MetricsFailure.NETWORK, vm.state.value.error)
        vm.refresh(); advanceUntilIdle()
        assertEquals(2, requests)
    }

    @Test fun successReplacesCacheAndErrorsStayDistinct() = runTest(dispatcher) {
        var failure: MetricsFailure? = null
        val newer = page.copy(reading = page.reading!!.copy(capturedAtMillis = 5678, interactions = 0))
        val source = object : PostMetricsSource {
            override suspend fun cached(postId: String) = page
            override suspend fun refresh(postId: String): PostMetricsPage {
                failure?.let { throw MetricsException(it) }; return newer
            }
        }
        val vm = PostMetricsViewModel(source, SavedStateHandle(mapOf("postId" to "local")))
        advanceUntilIdle(); assertEquals(newer, vm.state.value.page)
        MetricsFailure.entries.forEach {
            failure = it; vm.refresh(); advanceUntilIdle()
            assertEquals(it, vm.state.value.error)
            assertEquals(newer, vm.state.value.page)
        }
    }

    @Test fun policyBlockKeepsCachedTimestampAndOnlyRetriesOnUserRequest() = runTest(dispatcher) {
        var requests = 0
        var blocked = true
        val updated = page.copy(reading = page.reading!!.copy(capturedAtMillis = 5678))
        val source = object : PostMetricsSource {
            override suspend fun cached(postId: String) = page
            override suspend fun refresh(postId: String): PostMetricsPage {
                requests++
                if (blocked) throw MetricsException(MetricsFailure.TEMPORARILY_BLOCKED)
                return updated
            }
        }
        val vm = PostMetricsViewModel(source, SavedStateHandle(mapOf("postId" to "local")))
        advanceUntilIdle()
        assertEquals(1, requests)
        assertEquals(MetricsFailure.TEMPORARILY_BLOCKED, vm.state.value.error)
        assertEquals(page, vm.state.value.page)
        assertEquals(1234L, vm.state.value.page!!.reading!!.capturedAtMillis)
        assertFalse(vm.state.value.isLoading)
        blocked = false
        vm.refresh()
        advanceUntilIdle()
        assertEquals(2, requests)
        assertNull(vm.state.value.error)
        assertEquals(updated, vm.state.value.page)
    }

}
