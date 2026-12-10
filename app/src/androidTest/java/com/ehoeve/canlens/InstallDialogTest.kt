package com.ehoeve.canlens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehoeve.canlens.core.EspImage
import com.ehoeve.canlens.core.InstallSteps
import com.ehoeve.canlens.core.InstallSteps.Step
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The install dialog's content: one line per step, the DashKit's own lines folded away, the result in one line. */
@RunWith(AndroidJUnit4::class)
class InstallDialogTest {
    @get:Rule val compose = createComposeRule()

    private val app = EspImage.App("dashkit-firmware", "0.3.2", "Dec 10 2026", "03:46:55")
    private val raw = "I (512) esp_image: segment 0: paddr=00010020 vaddr=3c0a0020 size=2a3c4h"

    private fun steps(fail: Boolean) = InstallSteps().apply {
        start(Step.UPLOAD, "Sending 694 KiB")
        log(raw)
        uploaded(710_656, 710_656)
        start(Step.CHECK, "Verifying")
        log("I (900) mcp251xfd: bus1 stream 1200 frames")
        if (fail) fail(Step.CHECK, "The comma refused the image: sha256", oldFirmware = true)
        else { commit("79567d3"); confirmed(); done(Step.STAYS, "Confirmed valid") }
    }.snapshot()

    @Test fun aGoodInstallShowsOneLinePerStepAndTheResult() {
        compose.setContent { InstallContent(steps(fail = false), app, System.currentTimeMillis()) }
        compose.onNodeWithText("Installed 0.3.2 (79567d3) · confirmed valid").assertIsDisplayed()
        compose.onNodeWithText("Uploaded 694 KiB in", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText(raw, substring = true).assertCountEquals(0)
        // folded until asked for: the upload's line is behind the first "Details"
        compose.onAllNodesWithText("Details (1)")[0].assertIsDisplayed().performClick()
        compose.onNodeWithText(raw, substring = true).assertIsDisplayed()
    }

    @Test fun onlyTheFailedStepOpensItsDetails() {
        compose.setContent { InstallContent(steps(fail = true), app, System.currentTimeMillis()) }
        compose.onNodeWithText("I (900) mcp251xfd", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText(raw, substring = true).assertCountEquals(0)
        compose.onNodeWithText("the old firmware still runs", substring = true).assertIsDisplayed()
    }
}
