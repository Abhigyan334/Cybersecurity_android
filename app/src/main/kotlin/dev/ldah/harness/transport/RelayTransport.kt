package dev.ldah.harness.transport

import android.content.Context
import dev.ldah.harness.relay.RelayRunner

/**
 * D74 (Slice 17): the existing relay channel behind the [Transport] seam.
 * Behaviour is unchanged: [RelayRunner] starts the relay client (from the keep-alive
 * foreground service when persistence is armed), envelope handling goes through
 * [dev.ldah.harness.relay.EnvelopeCommands], and every row it writes carries transport `relay`.
 */
class RelayTransport(private val context: Context) : Transport {
    override val id: String = Transport.RELAY

    override fun start() {
        RelayRunner.start(context)
    }

    override fun stop() {
        RelayRunner.stop(context)
    }
}
