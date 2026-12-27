package tw.navihud.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.navihud.data.model.CameraAlertMode

class AmapVoiceEnginePassedChimeTest {

    @Test
    fun playsPassedChime_whenPassingAnnouncedCameraWhileMoving() {
        val result = AmapVoiceEngine.shouldPlayPassedChime(
            previousCameraId = "TECH-001",
            currentCameraId = null,
            previousDistanceMeters = 35.0,
            wasAnnounced = true,
            gpsSpeedKmh = 45,
            alertMode = CameraAlertMode.VOICE_ONLY,
            nowMs = 20_000L,
            lastPassedChimeMs = 0L
        )
        assertTrue(result)
    }

    @Test
    fun doesNotPlayPassedChime_whenSilentMode() {
        val result = AmapVoiceEngine.shouldPlayPassedChime(
            previousCameraId = "TECH-001",
            currentCameraId = null,
            previousDistanceMeters = 20.0,
            wasAnnounced = true,
            gpsSpeedKmh = 50,
            alertMode = CameraAlertMode.SILENT,
            nowMs = 20_000L,
            lastPassedChimeMs = 0L
        )
        assertFalse(result)
    }

    @Test
    fun doesNotPlayPassedChime_whenStationaryOrSameCameraOrCooldown() {
        assertFalse(
            AmapVoiceEngine.shouldPlayPassedChime(
                previousCameraId = "TECH-001",
                currentCameraId = null,
                previousDistanceMeters = 20.0,
                wasAnnounced = true,
                gpsSpeedKmh = 2,
                alertMode = CameraAlertMode.CHIME_AND_VOICE,
                nowMs = 20_000L,
                lastPassedChimeMs = 0L
            )
        )
        assertFalse(
            AmapVoiceEngine.shouldPlayPassedChime(
                previousCameraId = "TECH-001",
                currentCameraId = "TECH-001",
                previousDistanceMeters = 20.0,
                wasAnnounced = true,
                gpsSpeedKmh = 50,
                alertMode = CameraAlertMode.CHIME_AND_VOICE,
                nowMs = 20_000L,
                lastPassedChimeMs = 0L
            )
        )
        assertFalse(
            AmapVoiceEngine.shouldPlayPassedChime(
                previousCameraId = "TECH-001",
                currentCameraId = null,
                previousDistanceMeters = 20.0,
                wasAnnounced = true,
                gpsSpeedKmh = 50,
                alertMode = CameraAlertMode.CHIME_AND_VOICE,
                nowMs = 20_000L,
                lastPassedChimeMs = 18_000L
            )
        )
    }
}
