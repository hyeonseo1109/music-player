package com.hendo.hendomusic.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackNotificationPolicyTest {
    @Test
    fun restoredQueueDoesNotPublishBeforePlaybackStarts() {
        assertFalse(shouldPublishPlaybackNotification(false, false, true))
    }

    @Test
    fun actualPlaybackPublishesNotification() {
        assertTrue(shouldPublishPlaybackNotification(true, false, true))
    }

    @Test
    fun closedOrEmptyPlaybackDoesNotPublish() {
        assertFalse(shouldPublishPlaybackNotification(true, true, true))
        assertFalse(shouldPublishPlaybackNotification(true, false, false))
    }
}
