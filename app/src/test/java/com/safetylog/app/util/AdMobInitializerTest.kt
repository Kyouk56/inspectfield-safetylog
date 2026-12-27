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
    fun failedStartReleasesSlotAndStillReleasesQueuedCallers() {
        val fired = mutableListOf<String>()
        var attempts = 0
        AdMobInitializer.enqueue({ fired += "queued" }) {
            attempts++
            throw IllegalStateException("ads SDK unavailable")
        }

        assertEquals(1, attempts)
        assertEquals("queued callers still get control back", listOf("queued"), fired)

        // The slot was released, so a later banner retries initialization.
        val retryFired = mutableListOf<String>()
        AdMobInitializer.enqueue({ retryFired += "retry" }) { startInit(it) }
        assertEquals(1, completions.size)
        completions.single().invoke()
        assertEquals(listOf("retry"), retryFired)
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
