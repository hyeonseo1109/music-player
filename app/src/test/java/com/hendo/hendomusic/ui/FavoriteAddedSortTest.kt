package com.hendo.hendomusic.ui

import com.hendo.hendomusic.data.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class FavoriteAddedSortTest {
    private fun track(id: String, order: Int) = TrackEntity(
        id = id,
        mediaStoreId = null,
        uri = "content://track/$id",
        relativePath = null,
        fileName = "$id.mp3",
        title = id,
        artist = "artist",
        album = "album",
        albumArtist = null,
        durationMs = 1_000,
        dateAdded = 0,
        dateModified = 0,
        albumArtUri = null,
        isFavorite = true,
        favoriteOrder = order,
        updatedAt = order.toLong(),
    )

    @Test
    fun favoriteOrderCanBeShownInEitherDirection() {
        val tracks = listOf(track("middle", 2), track("first", 1), track("latest", 3))

        assertEquals(listOf("first", "middle", "latest"), sortFavoriteTracks(tracks, true).map { it.id })
        assertEquals(listOf("latest", "middle", "first"), sortFavoriteTracks(tracks, false).map { it.id })
    }
}
