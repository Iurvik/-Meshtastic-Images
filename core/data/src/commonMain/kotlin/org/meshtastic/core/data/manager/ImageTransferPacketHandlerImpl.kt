/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License
 * as published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.data.manager

import co.touchlab.kermit.Logger
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.repository.ImageTransferPacketHandler
import org.meshtastic.core.repository.images.ImageTransferProtocol
import org.meshtastic.proto.MeshPacket

/** Persists validated incoming image fragments without involving the text-message repository. */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ImageTransferPacketHandlerImpl(
    private val databaseProvider: DatabaseProvider,
) : ImageTransferPacketHandler {

    override suspend fun handleReceived(packet: MeshPacket, channel: Int) {
        val payload = packet.decoded?.payload?.toByteArray() ?: return
        if (!payload.isImageFragmentEnvelope()) return

        val fragment = try {
            ImageTransferProtocol.decodeImageFragment(payload)
        } catch (exception: IllegalArgumentException) {
            Logger.w(exception) { "Dropping malformed image fragment from ${packet.from}" }
            return
        }

        val senderNode = packet.from.toLong() and UINT32_MAX
        val timestamp = nowMillis
        val transfer = ImageTransferEntity(
            senderNode = senderNode,
            imageId = fragment.imageId,
            fragmentCount = fragment.fragmentCount,
            encodedSize = fragment.encodedSize,
            imageCrc32 = fragment.imageCrc32,
            isOutgoing = false,
            contactKey = "$channel${senderNode.toUInt()}",
            createdAt = timestamp,
            updatedAt = timestamp,
            lastFragmentAt = timestamp,
        )
        val storedFragment = ImageTransferFragmentEntity(
            senderNode = senderNode,
            imageId = fragment.imageId,
            fragmentIndex = fragment.fragmentIndex,
            fragmentData = fragment.fragmentData,
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = timestamp,
        )

        try {
            databaseProvider.withDb { db ->
                db.imageTransferDao().saveTransferWithFragment(transfer, storedFragment)
            }
        } catch (exception: IllegalArgumentException) {
            // Metadata or same-index byte conflicts are terminal for this transfer identity. Preserve the original
            // fragment and mark the transfer so it cannot accidentally be assembled from mixed data.
            databaseProvider.withDb { db ->
                db.imageTransferDao().getTransfer(senderNode, fragment.imageId)?.let { existing ->
                    db.imageTransferDao().updateTransfer(
                        existing.copy(
                            state = ImageTransferEntity.STATE_CONFLICT,
                            updatedAt = timestamp,
                        ),
                    )
                }
            }
            Logger.w(exception) {
                "Conflicting image fragment for sender=$senderNode imageId=${fragment.imageId}"
            }
        }
    }

    private fun ByteArray.isImageFragmentEnvelope(): Boolean =
        size >= 4 &&
            (this[0].toInt() and 0xFF) == MAGIC_0 &&
            (this[1].toInt() and 0xFF) == MAGIC_1 &&
            (this[2].toInt() and 0xFF) == ImageTransferProtocol.VERSION &&
            (this[3].toInt() and 0xFF) == ImageTransferProtocol.IMAGE_FRAGMENT_TYPE

    private companion object {
        const val MAGIC_0 = 0x4D
        const val MAGIC_1 = 0x49
        const val UINT32_MAX = 0xFFFF_FFFFL
    }
}
