package com.safetylog.app.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdMobInitializerTest {

    private val completions = mutableListOf<() -> Unit>()
    private lateinit var originalPoster: (() -> Unit) -> Unit

    @Before
    fun setUp() {
        AdMobInitializer.resetForTests()
        originalPoster = AdMobInitializer.runOnMainThread
        AdMobInitializer.runOnMainThread = { action -> action() }
        completions.clear()
    }

    @After
    fun tearDown() {
        AdMobInitializer.runOnMainThread = originalPoster
        AdMobInitializer.resetForTests()
    }

    private fun startInit(onComplete: () -> Unit) {
        completions += onComplete
    }

    @Test
    fun callersWaitForCompletionAndAllFireTogether() {
        val fired = mutableListOf<String>()

        AdMobInitializer.enqueue({ fired += "first" }) { startInit(it) }
        AdMobInitializer.enqueue({ fired += "second" }) { startInit(it) }

        assertEquals("only the first caller starts the SDK", 1, completions.size)
        assertTrue("no caller may be told ready before initialization completes", fired.isEmpty())

        completions.single().invoke()

        assertEquals(listOf("first", "second"), fired)
    }

    @Test
    fun callerAfterInitializationFiresImmediatelyAndDoesNotReinitialize() {
        val first = mutableListOf<String>()
        AdMobInitializer.enqueue({ first += "first" }) { startInit(it) }
        completions.single().invoke()
        assertEquals(listOf("first"), first)

        val later = mutableListOf<String>()
        AdMobInitializer.enqueue({ later += "later" }) { startInit(it) }

        assertEquals(listOf("later"), later)
        assertEquals("an initialized SDK must not be initialized again", 1, completions.size)
    }

    @Test
    fun withdrawnCallbackDoesNotFireAfterCompletion() {
        val fired = mutableListOf<String>()
        val withdraw = AdMobInitializer.enqueue({ fired += "disposed" }) { startInit(it) }
        AdMobInitializer.enqueue({ fired += "kept" }) { startInit(it) }

        withdraw()
        completions.single().invoke()

        assertEquals(listOf("kept"), fired)
    }

    @Test
    fun failedStartNotifiesQueuedCallersAsFailedAndReleasesTheSlot() {
        val ready = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var attempts = 0
        AdMobInitializer.enqueue({ ready += "queued" }, { failed += "queued" }) {
            attempts++
            throw IllegalStateException("ads SDK unavailable")
        }

        assertEquals(1, attempts)
        assertEquals("a failed init must never be reported as ready", emptyList<String>(), ready)
        assertEquals("queued callers are told initialization failed", listOf("queued"), failed)

        // The slot was released, so a later banner retries initialization and can succeed.
        val retryReady = mutableListOf<String>()
        val retryFailed = mutableListOf<String>()
        AdMobInitializer.enqueue({ retryReady += "retry" }, { retryFailed += "retry" }) { startInit(it) }
        assertEquals(1, completions.size)
        assertTrue("retry is queued until the SDK completes", retryReady.isEmpty())
        completions.single().invoke()
        assertEquals(listOf("retry"), retryReady)
        assertTrue(retryFailed.isEmpty())
    }

    @Test
    fun allQueuedCallersAreToldAboutAFailedInitialization() {
        val ready = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var nestedStarts = 0
        AdMobInitializer.enqueue({ ready += "first" }, { failed += "first" }) {
            // A second banner arrives while the first initialization is still in flight.
            AdMobInitializer.enqueue({ ready += "second" }, { failed += "second" }) {
                nestedStarts++
            }
            throw IllegalStateException("ads SDK unavailable")
        }

        assertTrue("no caller may be told ready after a failed init", ready.isEmpty())
        assertEquals(listOf("first", "second"), failed)
        assertEquals("the queued caller must not start its own SDK init", 0, nestedStarts)

        // The slot was released, so a later banner retries initialization.
        AdMobInitializer.enqueue({}, {}) { startInit(it) }
        assertEquals(1, completions.size)
    }

    @Test
    fun duplicateSdkCompletionIsIgnored() {
        val fired = mutableListOf<String>()
        AdMobInitializer.enqueue({ fired += "caller" }) { startInit(it) }

        completions.single().invoke()
        completions.single().invoke()

        assertEquals("the queued callback fires exactly once", listOf("caller"), fired)
    }
}
