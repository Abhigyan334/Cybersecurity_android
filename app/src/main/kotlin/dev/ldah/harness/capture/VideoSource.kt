package dev.ldah.harness.capture

/**
 * D91 (Slice 19): our own video packet format. The browser only ever sees this format
 * (`video.config` JSON control message, then `0x02` stream chunks on substream 1); swapping
 * the capture source needs no change in `web/`.
 */
data class VideoConfig(
    val captureSource: String,
    val codec: String,
    val width: Int,
    val height: Int,
    val deviceWidth: Int,
    val deviceHeight: Int,
    val csdAvcc: ByteArray,
    val codecString: String,
    val osIndicator: Boolean = false,
)

data class VideoPacket(
    val ptsUs: Long,
    val keyframe: Boolean,
    val payload: ByteArray,
)

sealed interface VideoEvent {
    data class Config(val config: VideoConfig) : VideoEvent
    data class Frame(val packet: VideoPacket) : VideoEvent
}

/**
 * D91: a capture source emits [VideoEvent.Config] (also again when the resolution changes
 * mid-session) and then a series of [VideoEvent.Frame]. [next] blocks; it returns null when
 * the stream ends or after [close].
 */
interface VideoSource {
    fun next(): VideoEvent?
    fun close()
}
