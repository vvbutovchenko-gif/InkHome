package app.inkhome.i18n

import app.inkhome.feature.home.Shelf
import app.inkhome.feature.home.ShelfMode
import app.inkhome.feature.panel.PanelStrings
import app.inkhome.feature.panel.PanelTimeFormatter
import app.inkhome.feature.wallpaper.WallpaperStrings
import app.inkhome.integration.cloudsync.CloudProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale

class AppLanguageTest {

    @After
    fun restoreDefaultTestLanguage() {
        I18n.setActiveLanguage(ResolvedLanguage.RU)
    }

    @Test
    fun systemModeSelectsRussianForRuAndEnglishForEnAndAnyOtherLocale() {
        assertEquals(ResolvedLanguage.RU, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.forLanguageTag("ru-RU")))
        assertEquals(ResolvedLanguage.RU, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.forLanguageTag("ru")))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.ENGLISH))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.US))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.GERMAN))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.FRENCH))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.SIMPLIFIED_CHINESE))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.SYSTEM, Locale.forLanguageTag("uk-UA")))
    }

    @Test
    fun explicitLanguagePreferenceOverridesSystemLocale() {
        assertEquals(ResolvedLanguage.RU, I18n.resolve(AppLanguagePreference.RUSSIAN, Locale.US))
        assertEquals(ResolvedLanguage.RU, I18n.resolve(AppLanguagePreference.RUSSIAN, Locale.GERMAN))
        assertEquals(ResolvedLanguage.EN, I18n.resolve(AppLanguagePreference.ENGLISH, Locale.forLanguageTag("ru-RU")))
    }

    @Test
    fun localizedStringsAndDateFormatSwitchCleanlyBetweenRussianAndEnglish() {
        val sampleMillis = LocalDateTime.of(2026, 12, 20, 14, 30)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()

        I18n.setActiveLanguage(ResolvedLanguage.RU)
        assertEquals("Воскресенье, 20 декабря", PanelTimeFormatter.formatDate(sampleMillis, ZoneOffset.UTC))
        assertEquals("Экран", PanelStrings.TITLE_CONTROL)
        assertEquals("Заставки", WallpaperStrings.SCREEN_TITLE)
        assertEquals("Моя полка", Shelf(emptyList(), hasCatalog = false).title)
        assertEquals("Одна книга", ShelfMode.SINGLE.label)
        assertEquals("Яндекс Диск", CloudProvider.YANDEX_DISK.displayName)
        assertEquals("Язык: Авто", AppLanguageStore.shortBadge(AppLanguagePreference.SYSTEM))

        I18n.setActiveLanguage(ResolvedLanguage.EN)
        assertEquals("Sunday, December 20", PanelTimeFormatter.formatDate(sampleMillis, ZoneOffset.UTC))
        assertEquals("Screen", PanelStrings.TITLE_CONTROL)
        assertEquals("Wallpapers", WallpaperStrings.SCREEN_TITLE)
        assertEquals("My shelf", Shelf(emptyList(), hasCatalog = false).title)
        assertEquals("Single book", ShelfMode.SINGLE.label)
        assertEquals("Yandex Disk", CloudProvider.YANDEX_DISK.displayName)
        assertEquals("Lang: Auto", AppLanguageStore.shortBadge(AppLanguagePreference.SYSTEM))
    }
}
