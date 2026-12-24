package dev.amatv.integration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioQualitySelectionTest {
    @Test fun aDeviceWithoutWidevineNeverSelectsAnEncryptedHlsRoute() {
        for (quality in AudioQuality.entries) for (atmos in listOf(false, true)) {
            val playable = AudioQualitySelection(quality, atmos).playableOn(widevineSupported = false)
            assertFalse(playable.needsWidevine)
            assertEquals(AudioQualitySelection(AudioQuality.High, atmosEnabled = false), playable)
        }
    }

    @Test fun aDeviceWithWidevineKeepsTheExactChoice() {
        for (quality in AudioQuality.entries) for (atmos in listOf(false, true)) {
            val selection = AudioQualitySelection(quality, atmos)
            assertEquals(selection, selection.playableOn(widevineSupported = true))
        }
        assertTrue(AudioQualitySelection(AudioQuality.Efficient).needsWidevine)
        assertTrue(AudioQualitySelection(AudioQuality.High, atmosEnabled = true).needsWidevine)
        assertFalse(AudioQualitySelection(AudioQuality.High).needsWidevine)
    }
}
