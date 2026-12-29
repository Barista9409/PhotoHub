package com.photohub.app

import android.app.ApplicationExitInfo
import com.photohub.app.data.TsNet
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TsNetExitTest {
    @Test fun closingOrUpdatingTheAppIsNotACrash() {
        assertFalse(TsNet.isCrash(ApplicationExitInfo.REASON_USER_REQUESTED, 0))
        assertFalse(TsNet.isCrash(ApplicationExitInfo.REASON_PACKAGE_UPDATED, 0))
        assertFalse(TsNet.isCrash(ApplicationExitInfo.REASON_LOW_MEMORY, 0))
        assertFalse(TsNet.isCrash(ApplicationExitInfo.REASON_SIGNALED, 9))
    }

    @Test fun aRealCrashStillTurnsItOff() {
        assertTrue(TsNet.isCrash(ApplicationExitInfo.REASON_CRASH_NATIVE, 0))
        assertTrue(TsNet.isCrash(ApplicationExitInfo.REASON_SIGNALED, 6))
        assertTrue(TsNet.isCrash(ApplicationExitInfo.REASON_EXIT_SELF, 2))
        assertTrue(TsNet.isCrash(ApplicationExitInfo.REASON_UNKNOWN, 0))
    }
}
