package com.mobilerun.portal.core

import org.junit.Assert.assertTrue
import org.junit.Test

class IslandNotificationTest {
    @Test
    fun focusParamHasIslandStructure() {
        val json = IslandNotificationManager.focusParamJson(
            title = "shark 操控中", label = "打开应用", short = "打开应用", accentHex = "#FF7A9E",
        )
        assertTrue(json.contains("\"param_v2\""))
        assertTrue(json.contains("\"param_island\""))
        assertTrue(json.contains("\"bigIslandArea\""))
        assertTrue(json.contains("\"smallIslandArea\""))
        assertTrue(json.contains("miui.focus.pic_imageText"))
        assertTrue(json.contains("\"filterWhenNoPermission\":false"))
        assertTrue(json.toByteArray().size < 3072)
    }

    @Test
    fun focusParamEscapesQuotes() {
        val json = IslandNotificationManager.focusParamJson("a\"b", "c\\d", "e", "#000000")
        assertTrue(json.contains("a\\\"b"))
        assertTrue(json.contains("c\\\\d"))
    }
}
