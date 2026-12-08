package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiLogPathTest {
    @Test fun relativePathsPassThrough() {
        assertEquals("comma/rec/a.log.zst", ApiLogPath.normalize("comma/rec/a.log.zst"))
        assertEquals("comma/rec/a.log.zst", ApiLogPath.normalize("Download/CANLens/comma/rec/a.log.zst"))
        assertEquals("comma/rec/a.log.zst", ApiLogPath.normalize("/sdcard/Download/CANLens/comma/rec/a.log.zst"))
        assertEquals("comma/rec/a.log.zst", ApiLogPath.normalize("/storage/emulated/0/Download/CANLens/comma/rec/a.log.zst"))
    }

    @Test fun traversalAndOutsideAreRefused() {
        fun refuses(raw: String) = try { ApiLogPath.normalize(raw); false } catch (e: IllegalArgumentException) { true }
        assertTrue(refuses(""))
        assertTrue(refuses("../etc/passwd"))
        assertTrue(refuses("comma/../dbc/x.dbc"))
        assertTrue(refuses("/etc/passwd"))
        assertTrue(refuses("/sdcard/Download/other/a.log"))
        assertTrue(refuses("comma/foo/\u0000bar.log"))
    }

    @Test fun mediaStoreSplitsFolderAndName() {
        assertEquals("Download/CANLens/comma/rec/" to "a.log.zst", ApiLogPath.mediaStoreLocation("comma/rec/a.log.zst"))
    }

    @Test fun logNameFilter() {
        assertTrue(ApiLogPath.isLogName("can-log-comma-2026-11-30.log.zst"))
        assertTrue(ApiLogPath.isLogName("rlog.bz2"))
        assertTrue(ApiLogPath.isListedRelative("comma/rec/a.log.zst"))
        assertFalse(ApiLogPath.isListedRelative("dbc/car.dbc"))
        // the device logs beside a recording are not CAN logs
        assertFalse(ApiLogPath.isListedRelative("comma/can-log-comma-2026-12-08-134501/comma-log-2026-12-08-134501.log"))
        assertFalse(ApiLogPath.isLogName("dashkit-log-2026-12-08-134501.log"))
        assertFalse(ApiLogPath.isLogName("api-token.txt"))
        assertFalse(ApiLogPath.isLogName("api-token-write.txt"))
    }
}
