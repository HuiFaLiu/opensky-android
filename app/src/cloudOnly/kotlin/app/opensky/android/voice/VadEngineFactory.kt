package app.opensky.android.voice

import android.content.Context

/** `cloudOnly` flavor: +0 MB pure-Kotlin AdaptiveEnergyZcrVad. */
object VadEngineFactory {
    fun create(@Suppress("UNUSED_PARAMETER") context: Context? = null): VadEngine =
        AdaptiveEnergyZcrVad()
}
