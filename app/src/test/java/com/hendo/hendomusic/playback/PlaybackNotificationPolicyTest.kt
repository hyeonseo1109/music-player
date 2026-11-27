package com.hendo.hendomusic.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.media3.common.Player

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

    @Test
    fun pauseActionTracksPlaybackIntentAcrossBufferingAndReadyStates() {
        assertTrue(shouldShowPauseNotificationAction(true, Player.STATE_BUFFERING))
        assertTrue(shouldShowPauseNotificationAction(true, Player.STATE_READY))
        assertFalse(shouldShowPauseNotificationAction(false, Player.STATE_READY))
        assertFalse(shouldShowPauseNotificationAction(true, Player.STATE_ENDED))
        assertFalse(shouldShowPauseNotificationAction(true, Player.STATE_IDLE))
    }
}
