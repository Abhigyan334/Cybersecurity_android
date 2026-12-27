package dev.ldah.harness.transport

import android.content.Context
import dev.ldah.harness.p2p.P2pIceServer
import dev.ldah.harness.p2p.P2pLink
import dev.ldah.harness.p2p.P2pLinkException
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * D81: WebRTC dependency holder. `io.getstream:stream-webrtc-android:1.3.10` (Apache-2.0),
 * data channels only: no media, no camera/microphone permissions, no video factories.
 * Native ABIs kept: arm64-v8a + x86_64 (x86_64 is required by the CI emulator).
 */
object WebRtcRuntime {
    @Volatile
    private var factory: PeerConnectionFactory? = null

    fun factory(app: Context): PeerConnectionFactory {
        factory?.let { return it }
        synchronized(this) {
            factory?.let { return it }
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(app.applicationContext)
                    .createInitializationOptions(),
            )
            val created = PeerConnectionFactory.builder().createPeerConnectionFactory()
            factory = created
            return created
        }
    }
}

/**
 * D81: [P2pLink] over a real WebRTC peer connection. One data channel, label `ldah/ctrl`,
 * ordered + reliable, protocol `ldah/p2p/1`. ICE servers come from runtime config
 * (empty in CI). The harness is the offerer; candidates are gathered before the offer and
 * answer are sent (non-trickle SDP).
 */
class WebRtcLink(
    app: Context,
    private val iceServers: List<P2pIceServer>,
    private val log: (String) -> Unit = {},
) : P2pLink {
    private val factory = WebRtcRuntime.factory(app)
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var port: WebRtcPort? = null
    private val portOpen = CountDownLatch(1)
    private val gatheringDone = CountDownLatch(1)

    @Volatile
    private var failure: P2pLinkException? = null

    @Volatile
    private var selectedPair: String = "unknown"

    override fun createOffer(): String {
        val servers = ArrayList<PeerConnection.IceServer>()
        for (server in iceServers) {
            for (url in server.urls) {
                servers.add(
                    if (server.username != null || server.credential != null) {
                        PeerConnection.IceServer(url, server.username ?: "", server.credential ?: "")
                    } else {
                        PeerConnection.IceServer(url)
                    },
                )
            }
        }
        val config = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }
        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED) {
                    failure = P2pLinkException("ice_failed", "ICE connection failed")
                    portOpen.countDown()
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.countDown()
            }

            override fun onIceCandidate(candidate: IceCandidate) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onSelectedCandidatePairChanged(event: org.webrtc.CandidatePairChangeEvent) {
                selectedPair = pairTypeFromSdp(event.local?.sdp, event.remote?.sdp)
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (newState == PeerConnection.PeerConnectionState.FAILED) {
                    failure = P2pLinkException("ice_failed", "peer connection failed")
                    portOpen.countDown()
                }
            }

            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {}
        }
        val connection = factory.createPeerConnection(config, observer)
            ?: throw P2pLinkException("peer_connection_failed", "PeerConnectionFactory returned null")
        pc = connection
        val init = DataChannel.Init().apply {
            ordered = true
            maxRetransmits = -1
            maxRetransmitTimeMs = -1
            protocol = "ldah/p2p/1"
            negotiated = false
        }
        val channel = connection.createDataChannel("ldah/ctrl", init)
            ?: throw P2pLinkException("data_channel_failed", "createDataChannel returned null")
        dc = channel
        port = WebRtcPort(
            channel = channel,
            onOpenSignal = { portOpen.countDown() },
            onClosedSignal = { reason ->
                if (failure == null) failure = P2pLinkException(reason, "data channel closed")
                portOpen.countDown()
            },
        )
        val offerRef = AtomicReference<SessionDescription?>()
        val localSet = CountDownLatch(1)
        val offerError = AtomicReference<String?>()
        connection.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    connection.setLocalDescription(
                        object : SdpObserver {
                            override fun onCreateSuccess(sdp2: SessionDescription) {}
                            override fun onSetSuccess() {
                                localSet.countDown()
                            }

                            override fun onCreateFailure(error: String) {
                                offerError.set(error)
                                localSet.countDown()
                            }

                            override fun onSetFailure(error: String) {
                                offerError.set(error)
                                localSet.countDown()
                            }
                        },
                        sdp,
                    )
                }

                override fun onSetSuccess() {}
                override fun onCreateFailure(error: String) {
                    offerError.set(error)
                    localSet.countDown()
                }

                override fun onSetFailure(error: String) {
                    offerError.set(error)
                    localSet.countDown()
                }
            },
            MediaConstraints(),
        )
        if (!localSet.await(CREATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw P2pLinkException("offer_failed", "createOffer timed out")
        }
        offerError.get()?.let { throw P2pLinkException("offer_failed", it) }
        // Non-trickle: wait until gathering is complete (or 3 s), then take the local SDP.
        gatheringDone.await(GATHER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val local = connection.localDescription
            ?: throw P2pLinkException("offer_failed", "no local description after setLocalDescription")
        offerRef.set(local)
        log("LDAH_P2P_OFFER_READY sdp_bytes=${local.description.length}")
        return local.description
    }

    override fun acceptAnswer(sdp: String, timeoutMs: Long): MessagePort {
        val connection = pc ?: throw P2pLinkException("offer_failed", "no peer connection")
        val setDone = CountDownLatch(1)
        val setError = AtomicReference<String?>()
        connection.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(sdp2: SessionDescription) {}
                override fun onSetSuccess() {
                    setDone.countDown()
                }

                override fun onCreateFailure(error: String) {
                    setError.set(error)
                    setDone.countDown()
                }

                override fun onSetFailure(error: String) {
                    setError.set(error)
                    setDone.countDown()
                }
            },
            SessionDescription(SessionDescription.Type.ANSWER, sdp),
        )
        if (!setDone.await(SET_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw P2pLinkException("answer_rejected", "setRemoteDescription timed out")
        }
        setError.get()?.let { throw P2pLinkException("answer_rejected", it) }
        if (!portOpen.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw P2pLinkException("ice_failed", "data channel did not open within $timeoutMs ms")
        }
        failure?.let { throw it }
        val p = port ?: throw P2pLinkException("data_channel_failed", "no data channel port")
        if (dc?.state() != DataChannel.State.OPEN) {
            throw P2pLinkException("data_channel_failed", "data channel state is ${dc?.state()}")
        }
        refreshSelectedPair(connection)
        return p
    }

    override fun candidatePairType(): String {
        if (selectedPair != "unknown") return selectedPair
        val connection = pc ?: return "unknown"
        refreshSelectedPair(connection)
        return selectedPair
    }

    private fun refreshSelectedPair(connection: PeerConnection) {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<RTCStatsReport?>()
        runCatching {
            connection.getStats { report ->
                ref.set(report)
                latch.countDown()
            }
        }
        if (!latch.await(STATS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return
        val stats = ref.get()?.statsMap ?: return
        val pair = stats.values.firstOrNull { stat ->
            stat.type == "candidate-pair" &&
                (stat.members["nominated"] == true || stat.members["selected"] == true) &&
                (stat.members["state"] == "succeeded" || stat.members["state"] == null)
        } ?: stats.values.firstOrNull { it.type == "candidate-pair" && it.members["state"] == "succeeded" }
            ?: return
        val local = stats[pair.members["localCandidateId"] as? String]?.members?.get("candidateType") as? String
        val remote = stats[pair.members["remoteCandidateId"] as? String]?.members?.get("candidateType") as? String
        val derived = pairType(local, remote)
        if (derived != "unknown") {
            selectedPair = derived
            log("LDAH_P2P_CANDIDATE_PAIR type=$derived local_type=${local ?: "unknown"} remote_type=${remote ?: "unknown"}")
        }
    }

    override fun close() {
        runCatching { port?.close() }
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        port = null
        dc = null
        pc = null
    }

    private fun pairTypeFromSdp(localSdp: String?, remoteSdp: String?): String =
        pairType(typFromSdp(localSdp), typFromSdp(remoteSdp))

    private fun typFromSdp(sdp: String?): String? {
        if (sdp == null) return null
        val match = Regex(" typ (host|srflx|prflx|relay)").find(sdp) ?: return null
        return match.groupValues[1]
    }

    companion object {
        private const val CREATE_TIMEOUT_MS = 5_000L
        private const val SET_TIMEOUT_MS = 5_000L
        private const val GATHER_TIMEOUT_MS = 3_000L
        private const val STATS_TIMEOUT_MS = 1_500L

        /**
         * D82/D90 (Slice 18): selected candidate-pair type host / prflx / srflx / relay, best
         * effort (unknown when unparsed). A peer-reflexive candidate (`prflx`) is reported as
         * `prflx`: it means no STUN server was involved (the peer's NAT mapped an address that
         * the peer then learned through connectivity checks). With `iceServers: []` a
         * successful pair is `host` or `prflx`; `srflx` only appears when a STUN server is
         * configured and reachable.
         */
        fun pairType(local: String?, remote: String?): String {
            val types = listOfNotNull(local, remote)
            if (types.isEmpty()) return "unknown"
            if (types.any { it == "relay" }) return "relay"
            if (types.any { it == "srflx" }) return "srflx"
            if (types.any { it == "prflx" }) return "prflx"
            if (types.all { it == "host" }) return "host"
            return "unknown"
        }
    }
}

/** D78/D81: [MessagePort] over one WebRTC data channel. */
class WebRtcPort(
    private val channel: DataChannel,
    private val onOpenSignal: () -> Unit,
    private val onClosedSignal: (String) -> Unit,
) : MessagePort {
    @Volatile
    private var messageHandler: ((ByteArray) -> Unit)? = null

    @Volatile
    private var openHandler: (() -> Unit)? = null

    @Volatile
    private var closeHandler: ((String) -> Unit)? = null

    @Volatile
    private var opened = false

    init {
        channel.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    when (channel.state()) {
                        DataChannel.State.OPEN -> {
                            opened = true
                            openHandler?.invoke()
                            onOpenSignal()
                        }
                        DataChannel.State.CLOSING, DataChannel.State.CLOSED -> {
                            closeHandler?.invoke("channel_closed")
                            onClosedSignal("channel_closed")
                        }
                        else -> {}
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val data = buffer.data
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    messageHandler?.invoke(bytes)
                }
            },
        )
    }

    override fun send(data: ByteArray) {
        runCatching { channel.send(DataChannel.Buffer(ByteBuffer.wrap(data), true)) }
    }

    override fun onMessage(handler: (ByteArray) -> Unit) {
        messageHandler = handler
    }

    override fun onOpen(handler: () -> Unit) {
        openHandler = handler
        if (opened) handler()
    }

    override fun onClose(handler: (reason: String) -> Unit) {
        closeHandler = handler
    }

    override fun bufferedAmount(): Long = runCatching { channel.bufferedAmount() }.getOrDefault(0L)

    override fun close() {
        runCatching { channel.close() }
    }
}
