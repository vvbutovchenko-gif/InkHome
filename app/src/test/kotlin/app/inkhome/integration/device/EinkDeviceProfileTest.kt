package app.inkhome.integration.device

import app.inkhome.contracts.Section
import app.inkhome.integration.light.FakeAndroidLightEnvironment
import app.inkhome.integration.light.LightPowerState
import app.inkhome.integration.light.LightWriteOutcome
import app.inkhome.integration.light.MeebookLightAdapter
import app.inkhome.integration.light.SystemBrightnessSnapshot
import app.inkhome.integration.refresh.AndroidRefreshEnvironment
import app.inkhome.integration.refresh.MeebookRefreshAdapter
import app.inkhome.integration.refresh.RefreshExecutionResult
import app.inkhome.integration.refresh.RefreshTrigger
import app.inkhome.integration.refresh.ResolvedRefreshTarget
import app.inkhome.integration.refresh.SettingsLaunchOutcome
import app.inkhome.integration.settings.FakeAndroidSettingsEnvironment
import app.inkhome.integration.settings.MeebookSettingsAdapter
import app.inkhome.integration.settings.SettingsActions
import app.inkhome.integration.settings.SettingsOpenOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EinkDeviceProfileTest {

    @Test
    fun resolvesExactMeebookE6ProfileAndPreservesVerifiedScale() {
        val profile = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint(
                manufacturer = "Meebook",
                brand = "Meebook",
                model = "E6",
                display = "V2.0.0-2026091515",
                sdkInt = 30,
                hasEinkFeature = true
            )
        )
        assertEquals(EinkDeviceFamily.MEEBOOK_BOYUE, profile.family)
        assertEquals("meebook-e6-v2", profile.profileId)
        assertEquals("Настройки MEE OS", profile.systemSettingsTitle)
        assertSame(MeebookLightAdapter.MEEBOOK_E6_SCALE, profile.lightScale)
        assertFalse(profile.supportsSystemDisplayFallback)
    }

    @Test
    fun resolvesOtherMeebookOnyxBigmePocketBookAndGenericProfiles() {
        val m7 = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint("Meebook", "Meebook", "M7", "V3.0.1", 30, true)
        )
        assertEquals(EinkDeviceFamily.MEEBOOK_BOYUE, m7.family)
        assertEquals("meebook-boyue", m7.profileId)
        assertTrue(m7.supportsSystemDisplayFallback)

        val boox = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint("ONYX", "ONYX", "Leaf2", "2024-05-10", 30, true)
        )
        assertEquals(EinkDeviceFamily.ONYX_BOOX, boox.family)
        assertEquals("onyx-boox", boox.profileId)
        assertEquals("Настройки системы", boox.systemSettingsTitle)
        assertTrue(boox.trustedSettingsPackages.contains("com.onyx.android.settings"))
        assertTrue(boox.supportsSystemDisplayFallback)

        val bigme = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint("Bigme", "Bigme", "B751C", "Bigme_OS_4.0", 30, true)
        )
        assertEquals(EinkDeviceFamily.BIGME, bigme.family)
        assertEquals("bigme", bigme.profileId)

        val pb = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint("PocketBook", "PocketBook", "PB700", "PB_Android_11", 30, true)
        )
        assertEquals(EinkDeviceFamily.POCKETBOOK, pb.family)
        assertEquals("pocketbook-android", pb.profileId)

        val generic = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint("ACME", "ACME", "Reader11", "REL", 30, false)
        )
        assertEquals(EinkDeviceFamily.GENERIC_ANDROID, generic.family)
        assertEquals("generic-android", generic.profileId)
        assertEquals("Настройки Android", generic.systemSettingsTitle)
    }

    @Test
    fun genericAndroidLightScaleIsMonotonicAndWorksWithLightAdapter() {
        val scale = GenericAndroidLinearLightScale()
        assertTrue(scale.matches("Leaf2", "any"))
        assertFalse(scale.matches("", "any"))
        assertNull(scale.rawToPercent(0, LightPowerState.UNKNOWN))
        assertNull(scale.rawToPercent(256, LightPowerState.UNKNOWN))
        assertEquals(0, scale.rawToPercent(50, LightPowerState.OFF))
        assertEquals(1, scale.rawToPercent(1, LightPowerState.UNKNOWN))
        assertEquals(100, scale.rawToPercent(255, LightPowerState.UNKNOWN))

        var prevRaw = 0
        for (pct in 1..100) {
            val conv = scale.percentToRaw(pct)
            assertEquals(pct, conv.appliedPercent)
            assertTrue("Raw must be non-decreasing", conv.targetRaw >= prevRaw)
            prevRaw = conv.targetRaw
        }

        val env = FakeAndroidLightEnvironment(
            deviceModel = "Leaf2",
            firmwareId = "BOOX-3.5"
        ).apply {
            snapshot = SystemBrightnessSnapshot(rawBrightness = 128, brightnessMode = 0)
            writeSettingsGranted = true
            writeSettingsInManifest = true
        }
        val booxProfile = EinkDeviceProfileRegistry.resolve(
            DeviceFingerprint("ONYX", "ONYX", "Leaf2", "BOOX-3.5", 30, true)
        )
        val adapter = MeebookLightAdapter(
            env = env,
            configuredScale = booxProfile.lightScale,
            fallbackHint = booxProfile.lightFallbackHint
        )
        val caps = adapter.probeCapabilities()
        assertTrue(caps.canReadPercent)
        assertTrue(caps.canWriteDirect)
        assertFalse(caps.canSwitchOff)
        assertEquals(booxProfile.lightFallbackHint, caps.fallbackHint)

        val target = booxProfile.lightScale.percentToRaw(40)
        val outcome = adapter.writeLevel(target.targetRaw, target.appliedPercent)
        assertTrue(outcome is LightWriteOutcome.Confirmed)
    }

    @Test
    fun nonMeebookRefreshAndSettingsGracefullyFallbackToAndroidDisplaySettings() {
        val launchedActions = mutableListOf<String>()
        val refreshEnv = object : AndroidRefreshEnvironment {
            override fun resolveRefreshSettingsTargets(
                action: String,
                preferredPackages: List<String>
            ): List<ResolvedRefreshTarget> = if (action == MeebookRefreshAdapter.ACTION_DISPLAY_SETTINGS) {
                listOf(ResolvedRefreshTarget("com.android.settings", "com.android.settings.DisplaySettings", true))
            } else {
                emptyList()
            }

            override fun launchSettingsTarget(action: String, target: ResolvedRefreshTarget): SettingsLaunchOutcome {
                launchedActions += action
                return SettingsLaunchOutcome.LAUNCHED
            }
        }

        val refreshAdapter = MeebookRefreshAdapter(
            env = refreshEnv,
            enableAndroidDisplayFallback = true,
            fallbackHint = "Generic refresh hint"
        )
        val probe = refreshAdapter.probe()
        assertTrue(probe.settingsActionAvailable)
        assertEquals("Generic refresh hint", probe.fallbackHint)
        val openRes = refreshAdapter.openRefreshSettings()
        assertTrue(openRes is RefreshExecutionResult.SettingsOpened)
        assertEquals(listOf(MeebookRefreshAdapter.ACTION_DISPLAY_SETTINGS), launchedActions)
        val execRes = refreshAdapter.executeFullRefresh(RefreshTrigger.MANUAL)
        assertTrue(execRes is RefreshExecutionResult.Unsupported)

        val settingsEnv = FakeAndroidSettingsEnvironment()
        settingsEnv.register(
            FakeAndroidSettingsEnvironment.verifiedTarget(
                action = SettingsActions.ACTION_DISPLAY_SETTINGS,
                packageName = "com.android.settings",
                className = "com.android.settings.DisplaySettings"
            ),
            FakeAndroidSettingsEnvironment.verifiedTarget(
                action = SettingsActions.ACTION_SYSTEM_SETTINGS,
                packageName = "com.android.settings",
                className = "com.android.settings.Settings"
            )
        )
        val settingsAdapter = MeebookSettingsAdapter(
            env = settingsEnv,
            extraTrustedPackages = setOf("com.onyx.android.settings"),
            enableAndroidDisplayPowerFallback = true
        )
        val powerRes = settingsAdapter.openSection(Section.POWER)
        assertEquals(SettingsOpenOutcome.DIRECT_OPENED, powerRes.outcome)
        assertEquals(SettingsActions.ACTION_DISPLAY_SETTINGS, powerRes.launchedAction)
        assertFalse(powerRes.usedFallback)
    }

    @Test
    fun wallpaperTargetSizeAdaptsPortraitDimensionsAndProtectsBounds() {
        assertEquals(1072 to 1448, EinkDeviceProfileRegistry.wallpaperTargetSize(1072, 1448))
        assertEquals(1072 to 1448, EinkDeviceProfileRegistry.wallpaperTargetSize(1448, 1072))
        assertEquals(1264 to 1680, EinkDeviceProfileRegistry.wallpaperTargetSize(1264, 1680))
        assertEquals(1404 to 1872, EinkDeviceProfileRegistry.wallpaperTargetSize(1872, 1404))
        assertEquals(1072 to 1448, EinkDeviceProfileRegistry.wallpaperTargetSize(0, 0))
        assertEquals(1072 to 1448, EinkDeviceProfileRegistry.wallpaperTargetSize(10000, 10000))
    }
}
