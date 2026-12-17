package com.photohub.app

import com.photohub.app.data.LogExportWorker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogExportDueTest {
    @Test fun noErrorsAtAllSendsNothing() = assertFalse(LogExportWorker.hasNew(newest = 0L, lastOk = 0L))

    @Test fun errorsAndNeverSentSends() = assertTrue(LogExportWorker.hasNew(newest = 1_000L, lastOk = 0L))

    @Test fun nothingNewSinceLastSendSendsNothing() = assertFalse(LogExportWorker.hasNew(newest = 1_000L, lastOk = 2_000L))

    @Test fun aNewErrorSinceLastSendSends() = assertTrue(LogExportWorker.hasNew(newest = 3_000L, lastOk = 2_000L))
}
