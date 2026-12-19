package app.livelingo.app

import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import app.livelingo.core.AudioSource
import kotlin.test.*

class AudioCapturePolicyTest {
    @Test fun sharedScreensKeepOrientationWithEvenCodecDimensions() {
        assertEquals(576 to 1280, liveScreenSize(1080, 2400))
        assertEquals(1280 to 576, liveScreenSize(2400, 1080))
        assertEquals(640 to 480, liveScreenSize(640, 480))
    }

    @Test fun playbackCapturesPermittedMediaUsagesAndNeverVoiceCalls() {
        val usages = playbackCaptureUsages(AudioSource.DEVICE_PLAYBACK)
        assertEquals(setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN), usages.toSet())
        assertFalse(AudioAttributes.USAGE_VOICE_COMMUNICATION in usages)
    }

    @Test fun removedTeamsSourceAndMicrophoneCannotBecomeUnfilteredPlayback() {
        assertFailsWith<IllegalArgumentException> { playbackCaptureUsages(AudioSource.TEAMS) }
        assertFailsWith<IllegalArgumentException> { playbackCaptureUsages(AudioSource.MICROPHONE) }
    }

    @Test fun foregroundTypeIsSelectedIndividuallyAndRespectsAndroidVersions() {
        listOf(AudioSource.DEVICE_PLAYBACK).forEach {
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, audioForegroundServiceType(it, 36))
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, audioForegroundServiceType(it, 29))
            assertFailsWith<IllegalArgumentException> { audioForegroundServiceType(it, 28) }
        }
        assertEquals(0, audioForegroundServiceType(AudioSource.MICROPHONE, 29))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, audioForegroundServiceType(AudioSource.MICROPHONE, 36))
    }

    @Test fun videoUsesTheMicrophoneAndOnlyItsSelectedCaptureType() {
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val camera = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        val projection = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        for (sdk in listOf(30, 34, 36)) {
            assertEquals(mic or camera, audioForegroundServiceType(AudioSource.MICROPHONE, sdk, LiveVideoSource.CAMERA))
            assertEquals(mic or projection, audioForegroundServiceType(AudioSource.MICROPHONE, sdk, LiveVideoSource.SCREEN))
        }
        assertEquals(0, audioForegroundServiceType(AudioSource.MICROPHONE, 29, LiveVideoSource.CAMERA))
        assertEquals(projection, audioForegroundServiceType(AudioSource.MICROPHONE, 29, LiveVideoSource.SCREEN))
        assertEquals(0, audioForegroundServiceType(AudioSource.MICROPHONE, 28, LiveVideoSource.SCREEN))
        for (source in listOf(AudioSource.DEVICE_PLAYBACK, AudioSource.TEAMS_CAPTIONS)) {
            assertFailsWith<IllegalArgumentException> { audioForegroundServiceType(source, 36, LiveVideoSource.SCREEN) }
        }
    }
}
