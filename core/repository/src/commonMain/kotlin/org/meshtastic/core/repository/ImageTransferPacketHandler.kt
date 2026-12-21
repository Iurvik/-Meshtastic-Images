package org.meshtastic.core.repository

import org.meshtastic.proto.MeshPacket

/** Receives and durably stores packets belonging to the private image-transfer protocol. */
interface ImageTransferPacketHandler {
    suspend fun handleReceived(packet: MeshPacket, contactKey: String)
}
