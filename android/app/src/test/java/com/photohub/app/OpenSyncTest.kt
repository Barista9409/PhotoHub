package com.photohub.app

import com.photohub.app.data.SyncWorker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenSyncTest {
    @Test fun firstOpeningAlwaysSyncs() = assertTrue(SyncWorker.openSyncDue(now = 5_000L, last = 0L))

    @Test fun comingBackWithinAMinuteDoesNot() = assertFalse(SyncWorker.openSyncDue(now = 100_000L, last = 70_000L))

    @Test fun comingBackAfterAMinuteDoes() = assertTrue(SyncWorker.openSyncDue(now = 200_000L, last = 100_000L))
}
