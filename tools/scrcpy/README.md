# Vendored scrcpy server (Slice 19, D92)

`scrcpy-server-v5.2.jar` is the unmodified server binary from the scrcpy v5.2 release
(https://github.com/Genymobile/scrcpy/releases/tag/v5.2), licensed under Apache-2.0
(`LICENSE` in this folder). The same file is bundled in the app as
`app/src/main/assets/scrcpy-server-v5.2.jar` and pushed to `/data/local/tmp` at run time.

The harness uses it for video only (`control=false`, `audio=false`,
`tunnel_forward=true`, fixed `scid=4c444148`, `video_codec=h264`, `max_size`,
`video_bit_rate`, `max_fps`). The stream parser in
`app/src/main/kotlin/dev/ldah/harness/capture/ScrcpyV52Parser.kt` matches this version's
sources (device/Streamer.java, device/DesktopConnection.java, video/SurfaceEncoder.java and
the client-side app/src/demuxer.c of the same tag).

SHA-256: see `SHA256SUMS` (also `ScrcpyVideoSource.SERVER_SHA256`).
The version string `5.2` lives in one constant: `ScrcpyVideoSource.SERVER_VERSION`.
