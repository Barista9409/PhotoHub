package com.photohub.app

import com.photohub.app.data.LogExportWorker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogExportDueTest {
    private val h = 60 * 60 * 1000L
    private val now = 1_000 * h

    @Test fun neverExportedIsDue() = assertTrue(LogExportWorker.exportDue(now, lastOk = 0L, lastTry = 0L, skipUntil = 0L))

    @Test fun exportedThisMorningIsNotDue() = assertFalse(LogExportWorker.exportDue(now, lastOk = now - 5 * h, lastTry = now - 5 * h, skipUntil = 0L))

    @Test fun twoDaysWithoutExportIsDue() = assertTrue(LogExportWorker.exportDue(now, lastOk = now - 48 * h, lastTry = now - 3 * h, skipUntil = 0L))

    @Test fun triedWithinTheHourWaits() = assertFalse(LogExportWorker.exportDue(now, lastOk = now - 48 * h, lastTry = now - h / 2, skipUntil = 0L))

    @Test fun notTheAdminPhoneWaits() = assertFalse(LogExportWorker.exportDue(now, lastOk = 0L, lastTry = now - 2 * h, skipUntil = now + 24 * h))
}
