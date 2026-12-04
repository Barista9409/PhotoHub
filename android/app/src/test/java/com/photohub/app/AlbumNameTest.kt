package com.photohub.app

import com.photohub.app.data.db.TimelineItem
import com.photohub.app.ui.suggestAlbumNames
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class AlbumNameTest {
    private fun item(at: LocalDateTime, place: String? = null) = TimelineItem(
        itemKey = "k$at", hash = "h$at", localUri = null, kind = "photo", takenAt = at.toInstant(ZoneOffset.ofHours(9)).toEpochMilli(),
        tz = 540, name = "a.jpg", stores = "nas", lat = null, lon = null, bytes = 1, w = null, h = null, duration = null, mime = null,
        place = place)

    @Test fun oneDayWithATown() {
        val items = (0..4).map { item(LocalDateTime.of(2024, 8, 10, 10 + it, 0), "新潟県 糸魚川市") }
        assertEquals(listOf("2024年8月10日 糸魚川市", "2024年8月10日 新潟県", "2024年8月10日", "糸魚川市"), suggestAlbumNames(items))
    }

    @Test fun daysInARowWithoutPlace() {
        val items = listOf(item(LocalDateTime.of(2024, 8, 10, 9, 0)), item(LocalDateTime.of(2024, 8, 12, 9, 0)))
        assertEquals(listOf("2024年8月10日〜12日"), suggestAlbumNames(items))
    }

    @Test fun months() {
        val items = listOf(item(LocalDateTime.of(2024, 8, 1, 9, 0)), item(LocalDateTime.of(2024, 9, 30, 9, 0)))
        assertEquals(listOf("2024年8月〜9月"), suggestAlbumNames(items))
    }
}
