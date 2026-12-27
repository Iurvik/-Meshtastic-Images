/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.service

import co.touchlab.kermit.Logger
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okio.ByteString.Companion.toByteString
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.model.ContactKey
import org.meshtastic.core.model.NodeAddress
import org.meshtastic.core.repository.ConnectionIdentity
import org.meshtastic.core.repository.ImageTransferSender
import org.meshtastic.core.repository.ImageTransferPacketPacer
import org.meshtastic.core.repository.ImageTransferPacedDispatch
import org.meshtastic.core.repository.NodeManager
import org.meshtastic.core.repository.RadioInterfaceService
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.repository.runInSession
import org.meshtastic.core.repository.images.ImageTransferProtocol
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.sdk.PacedMessageHandle
import org.meshtastic.sdk.QueueReceipt
import org.meshtastic.sdk.RadioClient

/**
 * Resume transfers that already dispatched an initial fragment before starting a new image.
 * Among transfers in the same class, preserve FIFO order.
 */
/** A cached local node number is usable only after this exact radio session completes its handshake. */
internal fun localNodeNumForImageSession(
    identity: ConnectionIdentity?,
    session: RadioSessionContext,
): Int? = identity
    ?.takeIf { it.sessionGeneration == session.generation && it.address == session.address }
    ?.nodeNum

/** Only fragment zero starts an image's initial transmission interval. */
internal fun shouldRecordInitialImageDispatch(fragmentIndex: Int): Boolean = fragmentIndex == 0

internal fun prioritizeImageTransfersForScheduling(
    transfers: List<ImageTransferEntity>,
): List<ImageTransferEntity> = transfers.sortedWith(
    compareBy<ImageTransferEntity> { it.lastInitialDispatchAt == null }
        .thenBy { it.createdAt }
        .thenBy { it.imageId },
)

/** Finds coroutine cancellation wrapped by SDK transport exceptions. */
internal fun imageTransferCancellationCause(error: Throwable): CancellationException? {
    var current: Throwable? = error
    val seen = mutableListOf<Throwable>()
    while (current != null && seen.none { it === current }) {
        if (current is CancellationException) return current
        seen += current
        current = current.cause
    }
    return null
}

/** Treats dispatch cancellation as ambiguous and durably records it before propagating cancellation. */
internal suspend fun awaitImageDispatchOrPersistOnCancellation(
    awaitDispatch: suspend () -> Boolean,
    persistAmbiguous: suspend () -> Unit,
): Boolean = try {
    awaitDispatch()
} catch (cancelled: CancellationException) {
    persistAmbiguous()
    throw cancelled
} catch (error: Exception) {
    val cancellation = imageTransferCancellationCause(error)
    if (cancellation != null) {
        persistAmbiguous()
        throw cancellation
    }
    Logger.w(error) { "Image fragment dispatch outcome is ambiguous" }
    true
}

/**
 * If session cancellation interrupts admission waiting, the SDK-owned send may still progress.
 * Resolve its admission and dispatch outcome before allowing a replacement session to read PENDING.
 */
internal suspend fun awaitImageAdmissionOrPersistOnCancellation(
    awaitAdmission: suspend () -> Boolean,
    awaitDispatch: suspend () -> Boolean,
    persistDispatched: suspend () -> Unit,
): Boolean = try {
    awaitAdmission()
} catch (error: Exception) {
    val cancellation = imageTransferCancellationCause(error) ?: throw error
    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        if (awaitAdmission()) {
            // A successful dispatch result is just as important to persist as an ambiguous one:
            // the original caller is cancelled and will not reach the normal persistence path.
            if (awaitImageDispatchOrPersistOnCancellation(awaitDispatch, persistDispatched)) {
                persistDispatched()
            }
        }
    }
    throw cancellation
}

/**
 * Drains persisted outgoing image fragments through the SDK's paced transport.
 *
 * There is exactly one loop per active radio session. A fragment is marked dispatched only after the SDK confirms that
 * it left the paced host queue; radio queue receipts are recorded separately and are never treated as remote delivery.
 */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ImageTransferSenderImpl(
    private val databaseProvider: DatabaseProvider,
    private val radioInterfaceService: RadioInterfaceService,
    private val nodeManager: NodeManager,
    private val imageTransferPacketPacer: ImageTransferPacketPacer,
    applicationCoroutineScope: ApplicationCoroutineScope,
) : ImageTransferSender {

    // Persistence must survive orchestrator/service stop-start cycles. The app scope is process-wide;
    // radio workers remain owned by the per-start scope passed to start().
    private val persistenceQueue = ImageTransferPersistenceQueue(applicationCoroutineScope)

    override fun start(scope: CoroutineScope) {
        scope.launch {
            radioInterfaceService.activeSession.collectLatest { session ->
                if (session != null) {
                    radioInterfaceService.runInSession(session) {
                        drainSession(session)
                    }
                }
            }
        }
    }

    private suspend fun drainSession(session: RadioSessionContext) {
        // The previous radio session has fully stopped before this worker starts. Any remaining
        // DISPATCHING rows therefore belong to an interrupted attempt (including process death).
        // Receiver-side fragment persistence is idempotent, so requeueing closes the crash window
        // where the reservation committed but the first packet never reached the mesh.
        persistenceQueue.awaitIdle()
        databaseProvider.withDbForAddress(session.address) { db ->
            db.imageTransferDao().recoverInterruptedDispatches(nowMillis)
        } ?: return

        sessionLoop@ while (radioInterfaceService.isSessionActive(session)) {
            // Wait for an earlier session's app-lifetime write before reading PENDING fragments.
            persistenceQueue.awaitIdle()
            val client = radioInterfaceService.clientForSession(session) ?: return
            val nodeNum = localNodeNumForImageSession(nodeManager.connectionIdentity.value, session)
            if (nodeNum == null) {
                // A session is admitted before its handshake has necessarily published MyNodeInfo.
                // Keep this session's sender alive so persisted transfers resume as soon as identity is ready.
                delay(IDLE_POLL_MILLIS)
                continue
            }
            val localSender = nodeNum.toLong() and UINT32_MAX
            // Read from the database owned by this exact radio session. A global current-DB read
            // can race a device switch and pair one device's outbox with another device's radio.
            val snapshot = databaseProvider.withDbForAddress(session.address) { db ->
                db.imageTransferDao().getAllTransfersSnapshot()
            }
            if (snapshot == null) {
                delay(IDLE_POLL_MILLIS)
                continue@sessionLoop
            }
            val outgoing = prioritizeImageTransfersForScheduling(
                snapshot.filter {
                    it.isOutgoing && it.senderNode == localSender &&
                        it.state == ImageTransferEntity.STATE_IN_PROGRESS
                },
            )
            var candidate: ImageTransferEntity? = null
            var pending: ImageTransferFragmentEntity? = null
            for (transfer in outgoing) {
                val pendingFragments = databaseProvider.withDbForAddress(session.address) { db ->
                    db.imageTransferDao().getPendingOutgoingFragments(transfer.senderNode, transfer.imageId)
                }
                if (pendingFragments == null) {
                    delay(IDLE_POLL_MILLIS)
                    continue@sessionLoop
                }
                val firstPending = pendingFragments.firstOrNull()
                if (firstPending != null) {
                    candidate = transfer
                    pending = firstPending
                    break
                }
            }
            val transfer = candidate
            val fragment = pending
            if (transfer == null || fragment == null) {
                delay(IDLE_POLL_MILLIS)
                continue
            }

            // An already-started transfer resumes immediately. A new transfer observes the ten-minute
            // spacing from the last initial-fragment dispatch of any outgoing transfer, including completed ones.
            if (transfer.lastInitialDispatchAt == null) {
                val previousDispatch = snapshot.asSequence()
                    .filter { it.isOutgoing && it.senderNode == localSender }
                    .mapNotNull { it.lastInitialDispatchAt }
                    .maxOrNull()
                if (previousDispatch != null) {
                    val waitMillis = previousDispatch + MIN_TRANSFER_INTERVAL_MILLIS - nowMillis
                    if (waitMillis > 0) {
                        delay(waitMillis)
                        continue
                    }
                }
            }

            val payload = try {
                ImageTransferProtocol.encodeImageFragment(
                    ImageTransferProtocol.ImageFragmentPacket(
                        imageId = transfer.imageId,
                        fragmentIndex = fragment.fragmentIndex,
                        fragmentCount = transfer.fragmentCount,
                        encodedSize = transfer.encodedSize,
                        imageCrc32 = transfer.imageCrc32,
                        fragmentData = fragment.fragmentData,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Logger.e(error) { "Invalid persisted image fragment ${fragment.fragmentIndex}; isolating it" }
                persistenceQueue.enqueue {
                    databaseProvider.withDbForAddress(session.address) { db ->
                        db.imageTransferDao().setFragmentStatus(
                            transfer.senderNode, transfer.imageId, fragment.fragmentIndex,
                            ImageTransferFragmentEntity.STATUS_REJECTED, nowMillis,
                        )
                    } ?: error("No active database while rejecting an invalid image fragment")
                }
                continue
            }
            // Persist the reservation before the SDK can accept or dispatch the packet.
            // If the process dies at any point after this commit, the fragment cannot be
            // mistaken for a never-attempted PENDING fragment on the next process start.
            val reserved = persistenceQueue.enqueueAndAwait {
                databaseProvider.withDbForAddress(session.address) { db ->
                    db.imageTransferDao().claimFragmentForDispatch(
                        transfer.senderNode,
                        transfer.imageId,
                        fragment.fragmentIndex,
                        nowMillis,
                    ) > 0
                } ?: error("No active database while reserving image fragment dispatch")
            }
            if (!reserved) continue

            val packet = buildPacket(client, nodeNum, payload, ContactKey(transfer.contactKey).channel)
            val pacedDispatch = imageTransferPacketPacer.withPacedDispatch {
                val handle = try {
                    radioInterfaceService.sendPaced(session, packet)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.w(error) { "Could not enqueue image fragment ${fragment.fragmentIndex}" }
                    return@withPacedDispatch ImageTransferPacedDispatch<PacedMessageHandle>(
                        value = null, admitted = false, dispatched = false,
                    )
                } ?: return@withPacedDispatch ImageTransferPacedDispatch<PacedMessageHandle>(
                    value = null, admitted = false, dispatched = false,
                )

                val admitted = awaitImageAdmissionOrPersistOnCancellation(
                    awaitAdmission = { awaitAdmission(handle) },
                    awaitDispatch = { handle.awaitDispatch() },
                    persistDispatched = {
                        val dispatchedAt = nowMillis
                        persistenceQueue.enqueue {
                            persistDispatch(session.address, transfer, fragment, dispatchedAt)
                        }
                    },
                )
                if (!admitted) {
                    return@withPacedDispatch ImageTransferPacedDispatch(
                        value = handle, admitted = false, dispatched = false,
                    )
                }

                // Cancellation while awaiting dispatch is also ambiguous: persist before the
                // radio-session worker exits so a replacement session cannot blindly resend it.
                val confirmed = awaitImageDispatchOrPersistOnCancellation(
                    awaitDispatch = { handle.awaitDispatch() },
                    persistAmbiguous = {
                        val dispatchedAt = nowMillis
                        persistenceQueue.enqueue {
                            persistDispatch(session.address, transfer, fragment, dispatchedAt)
                        }
                    },
                )
                if (confirmed) {
                    // Normal confirmed/ambiguous-exception path is persisted below, after leaving the pacer.
                }
                ImageTransferPacedDispatch(value = handle, admitted = true, dispatched = confirmed)
            }
            val handle = pacedDispatch.value
            if (handle == null) {
                setFragmentPending(session.address, transfer, fragment)
                delay(RETRY_DELAY_MILLIS)
                continue
            }
            if (!pacedDispatch.admitted) {
                setFragmentPending(session.address, transfer, fragment)
                delay(RETRY_DELAY_MILLIS)
                continue
            }
            val dispatchConfirmed = pacedDispatch.dispatched

            if (!dispatchConfirmed) {
                val receipt = awaitReceiptSafely(handle)
                persistenceQueue.enqueue {
                    persistQueueReceipt(session.address, transfer, fragment, receipt)
                    if (isImageFragmentRetryable(receipt)) {
                        setFragmentPending(session.address, transfer, fragment)
                    } else {
                        persistDispatch(session.address, transfer, fragment, nowMillis)
                    }
                }
                continue
            }

            val dispatchedAt = nowMillis
            // Persist dispatch in the service scope before waiting for the queue receipt. If the session ends
            // during that wait, the replacement session still sees DISPATCHED rather than blindly resending.
            persistenceQueue.enqueue {
                persistDispatch(session.address, transfer, fragment, dispatchedAt)
            }

            val receipt = awaitReceiptSafely(handle)
            persistenceQueue.enqueue {
                persistQueueReceipt(session.address, transfer, fragment, receipt)
                if (receipt == QueueReceipt.Rejected || receipt == QueueReceipt.NotDispatched) {
                    setFragmentPending(session.address, transfer, fragment)
                }
            }
        }
    }

    private suspend fun awaitAdmission(handle: PacedMessageHandle): Boolean =
        try {
            handle.awaitAdmission()
        } catch (error: Exception) {
            imageTransferCancellationCause(error)?.let { throw it }
            Logger.w(error) { "Image fragment admission failed" }
            false
        }

    private fun buildPacket(client: RadioClient, nodeNum: Int, payload: ByteArray, channel: Int): MeshPacket {
        val hopLimit = client.configBundle.value?.configs?.firstNotNullOfOrNull { it.lora }
            ?.hop_limit?.takeIf { it > 0 } ?: DEFAULT_HOP_LIMIT
        val data = Data.Builder()
            .also {
                it.portnum = PortNum.PRIVATE_APP
                it.payload = payload.toByteString()
            }
            .build()
        return MeshPacket.Builder()
            .also {
                it.from = nodeNum
                it.to = NodeAddress.NODENUM_BROADCAST
                it.channel = channel
                it.id = client.nextPacketId().raw
                it.want_ack = false
                it.hop_limit = hopLimit
                it.decoded = data
            }
            .build()
    }

    private suspend fun persistDispatch(
        address: String,
        transfer: ImageTransferEntity,
        fragment: ImageTransferFragmentEntity,
        dispatchedAt: Long,
    ) {
        databaseProvider.withDbForAddress(address) { db ->
            val dao = db.imageTransferDao()
            val changed = dao.recordFragmentDispatch(
                transfer.senderNode,
                transfer.imageId,
                fragment.fragmentIndex,
                ImageTransferFragmentEntity.STATUS_DISPATCHED,
                dispatchedAt,
                null,
                dispatchedAt,
            )
            if (changed > 0 && shouldRecordInitialImageDispatch(fragment.fragmentIndex)) {
                dao.recordInitialDispatch(transfer.senderNode, transfer.imageId, dispatchedAt, dispatchedAt)
            }
        } ?: error("No active database while persisting image fragment dispatch")
    }

    private suspend fun awaitReceiptSafely(handle: PacedMessageHandle): QueueReceipt =
        try {
            handle.awaitQueueReceipt()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Logger.w(error) { "Image fragment queue receipt unavailable; preserving dispatch state" }
            QueueReceipt.Unconfirmed
        }

    private suspend fun setFragmentPending(
        address: String,
        transfer: ImageTransferEntity,
        fragment: ImageTransferFragmentEntity,
    ) {
        databaseProvider.withDbForAddress(address) { db ->
            db.imageTransferDao().setFragmentStatus(
                transfer.senderNode, transfer.imageId, fragment.fragmentIndex,
                ImageTransferFragmentEntity.STATUS_PENDING, nowMillis,
            )
        } ?: error("No active database while resetting image fragment status")
    }

    private suspend fun persistQueueReceipt(
        address: String,
        transfer: ImageTransferEntity,
        fragment: ImageTransferFragmentEntity,
        receipt: QueueReceipt,
    ) {
        databaseProvider.withDbForAddress(address) { db ->
            db.imageTransferDao().recordFragmentQueueReceipt(
                transfer.senderNode, transfer.imageId, fragment.fragmentIndex, receipt.name, nowMillis,
            )
        } ?: error("No active database while persisting image fragment queue receipt")
    }

    private companion object {
        const val DEFAULT_HOP_LIMIT = 3
        const val RETRY_DELAY_MILLIS = 1_000L
        const val IDLE_POLL_MILLIS = 5_000L
        const val MIN_TRANSFER_INTERVAL_MILLIS = 10 * 60 * 1_000L
        const val UINT32_MAX = 0xFFFF_FFFFL
    }
}
