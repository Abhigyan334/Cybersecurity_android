package dev.ldah.harness.capture

import android.content.Context
import dev.ldah.harness.commands.KadbShell

/**
 * D100 (Slice 20): the capture source selection is ONE compile-time constant. The release
 * value is [SCRCPY]. There is no UI, no settings key and no config field that can choose the
 * dormant [MediaProjectionVideoSource] in a release build (it needs a granted
 * MediaProjection consent that is not wired; see KNOWN_LIMITS.md).
 */
object CaptureSelection {
    const val SCRCPY = "scrcpy"
    const val MEDIA_PROJECTION = "media_projection"

    /** D100: compile-time selection; default and release value is [SCRCPY]. */
    const val SELECTED: String = SCRCPY

    /**
     * Builds the selected source. Only [SCRCPY] can be built: the dormant MediaProjection
     * fallback has no constructible path here (a different constant would fail closed).
     */
    fun create(
        app: Context,
        shell: KadbShell,
        port: Int,
        deviceWidth: Int,
        deviceHeight: Int,
        maxSize: Int,
        bitRate: Int,
        maxFps: Int,
        log: (String) -> Unit = {},
    ): ScrcpyVideoSource? = when (SELECTED) {
        SCRCPY -> ScrcpyVideoSource(
            app = app,
            shell = shell,
            port = port,
            deviceWidth = deviceWidth,
            deviceHeight = deviceHeight,
            maxSize = maxSize,
            bitRate = bitRate,
            maxFps = maxFps,
            log = log,
        )
        else -> null
    }

    /** Source class name for the selected constant (diagnostics and the D100 unit test). */
    fun selectedSourceClass(): String = when (SELECTED) {
        SCRCPY -> ScrcpyVideoSource::class.java.name
        MEDIA_PROJECTION -> MediaProjectionVideoSource::class.java.name
        else -> ""
    }
}
