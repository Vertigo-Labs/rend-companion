package com.projectrend.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameFolderTest {
    private val google = "com.google.android.documentsui"

    @Test
    fun thePhonesOwnPickerGoesFirst() {
        assertEquals(listOf(BUILT_IN_PICKER, google), pickerOrder(listOf(google, BUILT_IN_PICKER)))
    }

    @Test
    fun otherPickersKeepAndroidsOrderOnce() {
        val oem = "com.example.files"
        assertEquals(listOf(BUILT_IN_PICKER, google, oem), pickerOrder(listOf(google, oem, BUILT_IN_PICKER, google)))
        assertEquals(listOf(google), pickerOrder(listOf(google)))
        assertEquals(emptyList<String>(), pickerOrder(emptyList()))
    }

    @Test
    fun theGamesFilesOrPackageFolderCounts() {
        assertTrue(isGameFolderDocId("primary:Android/data/com.TechTreeGames.TheTower/files"))
        assertTrue(isGameFolderDocId("primary:Android/data/com.TechTreeGames.TheTower"))
        assertTrue(isGameFolderDocId("primary:android/data/com.techtreegames.thetower/files/"))
        // A provider whose ids are full paths.
        assertTrue(isGameFolderDocId("/storage/emulated/0/Android/data/com.TechTreeGames.TheTower/files"))
    }

    @Test
    fun anyOtherFolderDoesNot() {
        // What a refusing picker hands back when the player taps Use This Folder where it opened.
        assertFalse(isGameFolderDocId("primary:Download"))
        assertFalse(isGameFolderDocId("primary:Download/RendCompanion"))
        assertFalse(isGameFolderDocId("primary:Android/data/com.TechTreeGames.TheTower/files/sub"))
        assertFalse(isGameFolderDocId("primary:Android/data/com.TechTreeGames.TheTower2/files"))
        assertFalse(isGameFolderDocId("primary:Documents/Android/data/com.TechTreeGames.TheTowerX"))
        assertFalse(isGameFolderDocId("primary:"))
    }
}
