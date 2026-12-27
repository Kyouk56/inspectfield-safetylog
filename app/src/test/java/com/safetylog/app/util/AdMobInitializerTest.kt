package com.safetylog.app.util

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdMobInitializerTest {

    @After
    fun tearDown() {
        AdMobInitializer.resetForTests()
    }

    @Test
    fun initializationSlotIsClaimedOnlyOnce() {
        AdMobInitializer.resetForTests()
        assertTrue("first banner claims the initialization slot", AdMobInitializer.markInitialized())
        assertFalse("second banner must not initialize the SDK again", AdMobInitializer.markInitialized())
        assertFalse(AdMobInitializer.markInitialized())
    }

    @Test
    fun releasedSlotCanBeClaimedAgain() {
        AdMobInitializer.resetForTests()
        assertTrue(AdMobInitializer.markInitialized())
        AdMobInitializer.resetForTests()
        assertTrue("a failed init releases the slot for a later retry", AdMobInitializer.markInitialized())
    }
}
