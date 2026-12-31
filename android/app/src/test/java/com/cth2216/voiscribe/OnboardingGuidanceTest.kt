package com.cth2216.voiscribe

import android.os.Build
import com.cth2216.voiscribe.ui.RestrictedSettingsStepState
import com.cth2216.voiscribe.ui.isAccessibilityServiceListed
import com.cth2216.voiscribe.ui.restrictedSettingsStepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingGuidanceTest {
    @Test
    fun restrictedSettingsStepAutoSkipsWhenAccessibilityAlreadyEnabled() {
        assertEquals(
            RestrictedSettingsStepState.SKIPPED_ALREADY_ENABLED,
            restrictedSettingsStepState(accessibilityEnabled = true, sdkInt = Build.VERSION_CODES.TIRAMISU),
        )
        assertEquals(
            RestrictedSettingsStepState.SKIPPED_ALREADY_ENABLED,
            restrictedSettingsStepState(accessibilityEnabled = true, sdkInt = 35),
        )
    }

    @Test
    fun restrictedSettingsStepSkipsPreAndroid13Devices() {
        assertEquals(
            RestrictedSettingsStepState.NOT_APPLICABLE_PRE_ANDROID_13,
            restrictedSettingsStepState(accessibilityEnabled = false, sdkInt = Build.VERSION_CODES.S_V2),
        )
    }

    @Test
    fun restrictedSettingsStepShowsIfBlockedOnAndroid13Plus() {
        assertEquals(
            RestrictedSettingsStepState.NEEDED_IF_BLOCKED,
            restrictedSettingsStepState(accessibilityEnabled = false, sdkInt = Build.VERSION_CODES.TIRAMISU),
        )
        assertEquals(
            RestrictedSettingsStepState.NEEDED_IF_BLOCKED,
            restrictedSettingsStepState(accessibilityEnabled = false, sdkInt = 35),
        )
    }

    @Test
    fun accessibilityServiceListingMatchesExactPackagePrefix() {
        val pkg = "com.cth2216.voiscribe"
        assertTrue(isAccessibilityServiceListed("$pkg/.overlay.VoiscribeAccessibilityService", pkg))
        assertTrue(
            isAccessibilityServiceListed(
                "com.other.app/.Svc:$pkg/com.cth2216.voiscribe.overlay.VoiscribeAccessibilityService",
                pkg,
            ),
        )
        assertFalse(isAccessibilityServiceListed(null, pkg))
        assertFalse(isAccessibilityServiceListed("", pkg))
        assertFalse(isAccessibilityServiceListed("$pkg.other/.SomeService", pkg))
    }
}
