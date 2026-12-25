package com.urchi.jarvis.actions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceActionParserTest {

    @Test
    fun parsesOpenAppWithName() {
        assertEquals(DeviceAction.OpenApp("Telegram"), DeviceActionParser.parse("ACTION: open_app Telegram"))
    }

    @Test
    fun parsesActionLineInsideProse() {
        val reply = "Сейчас открою.\nACTION: play_saved_music\nГотово."
        assertEquals(DeviceAction.PlaySavedMusic, DeviceActionParser.parse(reply))
    }

    @Test
    fun parsesLatestVideoHandle() {
        assertEquals(
            DeviceAction.LatestVideo("edisonpts"),
            DeviceActionParser.parse("ACTION: latest_video edisonpts")
        )
    }

    @Test
    fun unknownActionIsRefused() {
        assertNull(DeviceActionParser.parse("ACTION: send_money 100"))
        assertNull(DeviceActionParser.parse("ACTION: delete_everything"))
    }

    @Test
    fun actionsWithMissingArgumentAreRefused() {
        assertNull(DeviceActionParser.parse("ACTION: open_app"))
        assertNull(DeviceActionParser.parse("ACTION: latest_video"))
    }

    @Test
    fun plainTextIsNotAnAction() {
        assertNull(DeviceActionParser.parse("Привет, как дела?"))
    }

    @Test
    fun vpnRequiresConfirmationAndOthersDoNot() {
        assertEquals(ActionRisk.CONFIRM, DeviceAction.OpenVpnSettings.risk)
        assertEquals(ActionRisk.LOW, DeviceAction.PlaySavedMusic.risk)
        assertEquals(ActionRisk.LOW, DeviceAction.OpenApp("x").risk)
        assertEquals(ActionRisk.LOW, DeviceAction.LatestVideo("x").risk)
    }
}
