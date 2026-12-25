package app.opensky.android

import app.opensky.android.backend.ShizukuActionBackend
import app.opensky.android.net.AdaptiveHttpTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V730OptionalTogglesAndReleaseContractTest {

    @Test
    fun adaptiveHttpTransportSelectsExperimentalHttp3OnlyWhenAllFlagsTrue() {
        assertEquals(
            AdaptiveHttpTransport.TransportProfile.WEAK_NET_HTTP3_EXPERIMENTAL,
            AdaptiveHttpTransport.selectTransportProfile(
                experimentalWeakNetEnabled = true,
                isWeakNetwork = true,
                httpEngineAvailable = true
            )
        )
    }

    @Test
    fun adaptiveHttpTransportFallsBackToStandardH2WhenAnyFlagFalse() {
        assertEquals(
            AdaptiveHttpTransport.TransportProfile.STANDARD_H2,
            AdaptiveHttpTransport.selectTransportProfile(
                experimentalWeakNetEnabled = false,
                isWeakNetwork = true,
                httpEngineAvailable = true
            )
        )
        assertEquals(
            AdaptiveHttpTransport.TransportProfile.STANDARD_H2,
            AdaptiveHttpTransport.selectTransportProfile(
                experimentalWeakNetEnabled = true,
                isWeakNetwork = false,
                httpEngineAvailable = true
            )
        )
        assertEquals(
            AdaptiveHttpTransport.TransportProfile.STANDARD_H2,
            AdaptiveHttpTransport.selectTransportProfile(
                experimentalWeakNetEnabled = true,
                isWeakNetwork = true,
                httpEngineAvailable = false
            )
        )
        assertEquals(
            AdaptiveHttpTransport.TransportProfile.STANDARD_H2,
            AdaptiveHttpTransport.selectTransportProfile(
                experimentalWeakNetEnabled = false,
                isWeakNetwork = false,
                httpEngineAvailable = false
            )
        )
    }

    @Test
    fun shizukuActionBackendEnabledForDispatchOnlyWhenAllFlagsTrue() {
        assertTrue(
            ShizukuActionBackend.isEnabledForDispatch(
                userToggleEnabled = true,
                shizukuAvailable = true,
                binderAlive = true
            )
        )
        assertFalse(
            ShizukuActionBackend.isEnabledForDispatch(
                userToggleEnabled = false,
                shizukuAvailable = true,
                binderAlive = true
            )
        )
        assertFalse(
            ShizukuActionBackend.isEnabledForDispatch(
                userToggleEnabled = true,
                shizukuAvailable = false,
                binderAlive = true
            )
        )
        assertFalse(
            ShizukuActionBackend.isEnabledForDispatch(
                userToggleEnabled = true,
                shizukuAvailable = true,
                binderAlive = false
            )
        )
        assertFalse(
            ShizukuActionBackend.isEnabledForDispatch(
                userToggleEnabled = false,
                shizukuAvailable = false,
                binderAlive = false
            )
        )
    }

    @Test
    fun prefsStoreResolveOfflineAsrPackDirHandlesNullAndFile() {
        assertNull(PrefsStore.resolveOfflineAsrPackDir(null))

        val baseDir = File("/tmp/opensky_test_files")
        val resolved = PrefsStore.resolveOfflineAsrPackDir(baseDir)
        assertEquals(File(baseDir, "sora_models/offline_asr"), resolved)
    }
}
