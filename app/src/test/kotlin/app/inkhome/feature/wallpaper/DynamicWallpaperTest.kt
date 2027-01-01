package app.inkhome.feature.wallpaper

import org.junit.Assert.assertEquals
import org.junit.Test

class DynamicWallpaperTest {

    @Test
    fun configEncodeDecodeRoundTripsAllModesAndDefaultsSafely() {
        val original = DynamicWallpaperConfig(
            sleepMode = SleepWallpaperMode.CURRENT_PAGE,
            powerOffMode = PowerOffWallpaperMode.CURRENT_BOOK_COVER,
            sleepCoverScale = ScaleMode.CROP,
            powerOffCoverScale = ScaleMode.FIT,
            lastSleepBookTitle = "Book A",
            lastPowerOffBookTitle = "Book B",
            wallpaperFolderUri = "content://com.android.externalstorage.documents/tree/primary%3AWallpaper"
        )
        val decoded = DynamicWallpaperConfig.decode(original.encode())
        assertEquals(original, decoded)

        val fallback = DynamicWallpaperConfig.decode(
            mapOf(
                DynamicWallpaperConfig.KEY_SLEEP_MODE to "UNKNOWN_MODE",
                DynamicWallpaperConfig.KEY_POWEROFF_MODE to null
            )
        )
        assertEquals(SleepWallpaperMode.CUSTOM_IMAGE, fallback.sleepMode)
        assertEquals(PowerOffWallpaperMode.CUSTOM_IMAGE, fallback.powerOffMode)
    }

    @Test
    fun mapsSleepModesToVerifiedMeeOsStandbyValuesAndStableFileNames() {
        assertEquals(
            DynamicWallpaperEngine.MEEOS_STANDBY_PICTURE,
            meeOsStandbyModeValueFor(SleepWallpaperMode.CUSTOM_IMAGE)
        )
        assertEquals(
            DynamicWallpaperEngine.MEEOS_STANDBY_PICTURE,
            meeOsStandbyModeValueFor(SleepWallpaperMode.CURRENT_BOOK_COVER)
        )
        assertEquals(
            DynamicWallpaperEngine.MEEOS_STANDBY_TRANSPARENT,
            meeOsStandbyModeValueFor(SleepWallpaperMode.CURRENT_PAGE)
        )
        assertEquals(false, meeOsStandbyOpenFlagFor(SleepWallpaperMode.CUSTOM_IMAGE))
        assertEquals(false, meeOsStandbyOpenFlagFor(SleepWallpaperMode.CURRENT_BOOK_COVER))
        assertEquals(true, meeOsStandbyOpenFlagFor(SleepWallpaperMode.CURRENT_PAGE))
        assertEquals("inkhome-current-sleep.png", DynamicWallpaperEngine.fileNameFor(WallpaperSlot.SLEEP))
        assertEquals("inkhome-current-poweroff.png", DynamicWallpaperEngine.fileNameFor(WallpaperSlot.POWER_OFF))
    }
}
