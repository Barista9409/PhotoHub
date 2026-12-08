package com.photohub.app

import com.photohub.app.data.db.DriveFile
import com.photohub.app.data.db.LocalSlim
import com.photohub.app.data.db.RemoteAlias
import com.photohub.app.data.db.RemoteSlim
import com.photohub.app.data.db.Timeline
import com.photohub.app.data.db.TimelineParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimelineTest {
    private val day = 86_400_000L
    private fun r(hash: String, file: String, at: Long, space: String = "mine", name: String = "$hash.jpg") =
        RemoteSlim(hash, file, "photo", "image/jpeg", at, 540, null, null, 1, 1, null, 10, name, "nas", space, null, 0)
    private fun l(id: Long, file: String?, at: Long, onNas: Boolean = false) =
        LocalSlim(id, "content://m/$id", "photo", "image/jpeg", "l$id.jpg", 10, at, 1, 1, null, null, file, onNas)
    private fun d(file: String, at: Long, name: String = "$file.jpg") = DriveFile(file, "drv-$file", name, 10, at, "image/jpeg")

    @Test fun oneEntryPerPhotoWithEveryPlaceItIs() {
        val p = TimelineParts(
            remote = listOf(r("R1", "F1", 100 * day), r("R2", "F2", 50 * day, space = "shared")),
            local = listOf(l(1, "F1", 100 * day), l(2, null, 70 * day, onNas = true), l(3, "F3", 60 * day)),
            drive = listOf(d("F1", 100 * day), d("F4", 40 * day), d("F5", 30 * day, name = "R2.jpg")),
            aliases = listOf(RemoteAlias("F3", "R1")))
        val mine = Timeline.build(p, setOf("mine", "minefam"), withPhoneAndDrive = true)
        // R1 (phone + Drive copy), the phone-only photo, F4 only in Drive; F3 is R1 with other bytes;
        // F5 is the shared R2 from Takeout (same name, same day? no: 20 days apart -> kept)
        assertEquals(listOf("R1", "local:2", "drive:F4", "drive:F5"), mine.map { it.itemKey })
        assertEquals("nas,phone,drive", mine[0].stores)
        assertEquals("content://m/1", mine[0].localUri)
        assertEquals("drv-F1", mine[0].driveId)
        assertEquals("phone,nas", mine[1].stores)
        val family = Timeline.build(p, setOf("shared", "family", "minefam", "granted"), withPhoneAndDrive = false)
        assertEquals(listOf("R2"), family.map { it.itemKey })
        assertNull(family[0].localUri)
    }

    @Test fun arrivalDateReplacedByThePhonesDate() {
        val p = TimelineParts(listOf(r("R1", "F1", 100 * day)), listOf(l(1, "F1", 10 * day)), emptyList(), emptyList())
        assertEquals(10 * day, Timeline.build(p, setOf("mine"), true)[0].takenAt)
    }

    @Test fun takeoutCopyOfTheSamePhotoIsNotShownTwice() {
        val p = TimelineParts(listOf(r("R1", "F1", 100 * day, name = "IMG_1.jpg")), emptyList(),
            listOf(d("F9", 100 * day + 3_600_000, name = "IMG_1.jpg")), emptyList())
        assertEquals(listOf("R1"), Timeline.build(p, setOf("mine"), true).map { it.itemKey })
    }
}
