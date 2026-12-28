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
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import okio.ByteString.Companion.toByteString
import org.meshtastic.core.common.di.ServiceScope
import org.meshtastic.core.common.util.handledLaunch
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.dao.INCOMING_TRANSFER_ADMISSION_REJECTED
import org.meshtastic.core.database.dao.RecoveryFragmentClaimResult
import org.meshtastic.core.database.dao.RecoveryFragmentClaimStatus
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.model.ContactKey
import org.meshtastic.core.model.NodeAddress
import org.meshtastic.core.repository.ConnectionIdentity
import org.meshtastic.core.repository.ImageTransferPacketHandler
import org.meshtastic.core.repository.ImageTransferPacketPacer
import org.meshtastic.core.repository.ImageTransferPacedDispatch
import org.meshtastic.core.repository.NodeManager
import org.meshtastic.core.repository.RadioInterfaceService
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.core.repository.images.ImageTransferProtocol
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.sdk.PacedMessageHandle
import org.meshtastic.sdk.QueueReceipt

/** Persists validated incoming image fragments without involving the text-message repository. */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ImageTransferPacketHandlerImpl(
    private val databaseProvider: DatabaseProvider,
    private val radioInterfaceService: RadioInterfaceService,
    private val nodeManager: NodeManager,
    private val scope: ServiceScope,
    private val imageTransferPacketPacer: ImageTransferPacketPacer,
) : ImageTransferPacketHandler {

    private val incomingPersistenceMutex = Mutex()
    // Exact duplicate packets share one persistence job while Room is unavailable.
    private val pendingIncomingFragments = MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
    private val scheduledIncomingRecoveries = MutableStateFlow<Set<IncomingRecoveryScheduleKey>>(emptySet())
    // Admission-rejected transfers retain only bounded metadata until a recovery hint is dispatched.
    private val pendingIncomingRecoveryHints = MutableStateFlow<Map<IncomingRecoveryHintKey, IncomingRecoveryHint>>(emptyMap())

    init {
        // A radio session may become active before its MyNodeInfo handshake. Retry assembly when
        // the matching session identity arrives, without ever using a cached node number.
        scope.handledLaunch {
            combine(radioInterfaceService.activeSession, nodeManager.connectionIdentity) { session, identity ->
                session to identity
            }.collectLatest { (session, identity) ->
                if (session != null &&
                    radioInterfaceService.isSessionActive(session) &&
                    identity?.address == session.address && identity.sessionGeneration == session.generation
                ) {
                    // Retry the whole emission if a bounded DB retry batch is exhausted. collectLatest
                    // cancels this work when either the session or its handshake identity changes.
                    retryIncomingImagePersistenceWhileActive(
                        isActive = {
                            radioInterfaceService.activeSession.value == session &&
                                radioInterfaceService.isSessionActive(session)
                        },
                    ) {
                        val incomplete = retryIncomingImagePersistence {
                            databaseProvider.withDbForAddress(session.address) { db ->
                                db.imageTransferDao()
                                    .getTransfersByState(ImageTransferEntity.STATE_IN_PROGRESS)
                                    .filterNot { it.isOutgoing }
                            } ?: throw IllegalStateException("No active database while completing incoming images")
                        }
                        incomplete.forEach { transfer ->
                            tryCompleteIncomingTransfer(session.address, transfer.senderNode, transfer.imageId)
                        }

                        // Recovery claims are durable too. Replay their still-reserved bits after
                        // process death, before a final-round request can be stranded forever.
                        val localNode = identity.nodeNum.toLong() and UINT32_MAX
                        val outgoing = retryIncomingImagePersistence {
                            databaseProvider.withDbForAddress(session.address) { db ->
                                db.imageTransferDao().getOutgoingTransfersInProgress()
                                    .filter { it.senderNode == localNode }
                            } ?: throw IllegalStateException("No active database while resuming outgoing image recovery")
                        }
                        outgoing.forEach { transfer ->
                            val requests = retryIncomingImagePersistence {
                                databaseProvider.withDbForAddress(session.address) { db ->
                                    db.imageTransferDao().getAllRecoveryRequests(transfer.senderNode, transfer.imageId)
                                } ?: throw IllegalStateException("No active database while reading outgoing recovery claims")
                            }
                            requests.filter { it.requestedMask != 0 }.forEach { request ->
                                val channel = runCatching { imageTransferChannel(transfer.contactKey) }.getOrNull()
                                    ?: return@forEach
                                dispatchClaimedRecoveryFragments(
                                    session = session,
                                    transfer = transfer,
                                    requesterNode = request.requesterNode,
                                    round = request.round,
                                    requestedMask = request.requestedMask,
                                    channel = channel,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Incomplete incoming transfers survive process death in Room. Re-arm their recovery timers
        // whenever a radio session becomes available so a restart cannot strand a partial image.
        scope.handledLaunch {
            radioInterfaceService.activeSession.collectLatest { session ->
                if (session != null && radioInterfaceService.isSessionActive(session)) {
                    // A transient DB outage must not permanently kill this session's cleanup/recovery
                    // collector. A new session emission cancels this retry loop through collectLatest.
                    retryIncomingImagePersistenceWhileActive(
                        isActive = {
                            radioInterfaceService.activeSession.value == session &&
                                radioInterfaceService.isSessionActive(session)
                        },
                    ) {
                        val address = session.address
                        // Run one cleanup immediately, then keep it periodic for this radio session.
                        val cutoff = nowMillis - TRANSFER_RETENTION_MILLIS
                        val deleted = retryIncomingImagePersistence {
                            databaseProvider.withDbForAddress(address) { db ->
                                db.imageTransferDao().deleteExpiredTransfers(cutoff)
                            } ?: throw IllegalStateException("No active database while pruning image transfers")
                        }
                        if (deleted > 0) Logger.i { "Pruned $deleted expired image transfers for radio $address" }
                        val incomplete = retryIncomingImagePersistence {
                            databaseProvider.withDbForAddress(address) { db ->
                                db.imageTransferDao()
                                    .getTransfersByState(ImageTransferEntity.STATE_IN_PROGRESS)
                                    .filterNot { it.isOutgoing }
                            } ?: throw IllegalStateException("No active database while resuming image recovery")
                        }
                        incomplete.forEach { transfer ->
                            val completed = tryCompleteIncomingTransfer(address, transfer.senderNode, transfer.imageId)
                            if (!completed) {
                                scheduleIncomingRecovery(
                                    session = session,
                                    senderNode = transfer.senderNode,
                                    imageId = transfer.imageId,
                                    observedAt = transfer.lastFragmentAt,
                                )
                            }
                        }

                        while (radioInterfaceService.isSessionActive(session)) {
                            delay(TRANSFER_CLEANUP_INTERVAL_MILLIS)
                            val cleanupCutoff = nowMillis - TRANSFER_RETENTION_MILLIS
                            val pruned = retryIncomingImagePersistence {
                                databaseProvider.withDbForAddress(address) { db ->
                                    db.imageTransferDao().deleteExpiredTransfers(cleanupCutoff)
                                } ?: throw IllegalStateException("No active database while pruning image transfers")
                            }
                            if (pruned > 0) Logger.i { "Pruned $pruned expired image transfers for radio $address" }
                        }
                    }
                }
            }
        }
    }

    override suspend fun handleReceived(packet: MeshPacket, contactKey: String) {
        val session = radioInterfaceService.activeSession.value ?: return
        val address = session.address
        val payload = packet.decoded?.payload?.toByteArray() ?: return
        if (payload.isRecoveryRequestEnvelope()) {
            handleRecoveryRequest(payload, address, packet.from.toLong() and UINT32_MAX, contactKey)
            return
        }
        if (payload.isRecoveryResponseEnvelope()) {
            handleRecoveryResponse(
                payload = payload,
                address = address,
                responderNode = packet.from.toLong() and UINT32_MAX,
                contactKey = contactKey,
            )
            return
        }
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
            contactKey = contactKey,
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

        // Coalesce identical packets while Room is unavailable. Different bytes or metadata for
        // the same transfer/index still get their own job so the DAO can detect a protocol conflict.
        val persistenceKey = IncomingFragmentPersistenceKey(
            address = address,
            senderNode = senderNode,
            imageId = fragment.imageId,
            fragmentIndex = fragment.fragmentIndex,
            fragmentCount = fragment.fragmentCount,
            encodedSize = fragment.encodedSize,
            imageCrc32 = fragment.imageCrc32,
            contactKey = contactKey,
            fragmentData = fragment.fragmentData.toList(),
        )
        when (reserveIncomingFragmentPersistence(pendingIncomingFragments, persistenceKey)) {
            IncomingFragmentAdmission.RESERVED -> Unit
            IncomingFragmentAdmission.DUPLICATE -> return
            IncomingFragmentAdmission.REJECTED -> {
                val hint = IncomingRecoveryHint(
                    key = IncomingRecoveryHintKey(
                        address = address,
                        sessionGeneration = session.generation,
                        senderNode = senderNode,
                        imageId = fragment.imageId,
                    ),
                    fragmentCount = fragment.fragmentCount,
                    encodedSize = fragment.encodedSize,
                    imageCrc32 = fragment.imageCrc32,
                    contactKey = contactKey,
                )
                when (reserveIncomingRecoveryHint(pendingIncomingRecoveryHints, hint)) {
                    IncomingRecoveryHintAdmission.RESERVED,
                    IncomingRecoveryHintAdmission.DUPLICATE,
                    -> scheduleRejectedIncomingRecovery(session, hint)
                    IncomingRecoveryHintAdmission.CONFLICT -> Logger.w {
                        "Conflicting rejected image recovery hint for sender=$senderNode imageId=${fragment.imageId}"
                    }
                    IncomingRecoveryHintAdmission.REJECTED -> Logger.w {
                        "Rejected image recovery hint registry is full; sender=$senderNode imageId=${fragment.imageId}"
                    }
                }
                Logger.w {
                    "Dropping incoming image fragment: pending admission capacity reached " +
                        "(sender=$senderNode imageId=${fragment.imageId} index=${fragment.fragmentIndex})"
                }
                return
            }
        }

        // Keep the validated packet in this service-scoped job until Room accepts it. Each bounded
        // retry batch releases the mutex before backing off, so one unavailable database cannot
        // permanently block other incoming transfers.
        try {
            retryIncomingImagePersistenceWhileActive(
                isActive = { radioInterfaceService.isSessionActive(session) },
            ) {
                incomingPersistenceMutex.withLock {
                    var terminalConflict = false
                    var conflictSnapshot: Pair<ImageTransferEntity, List<ImageTransferFragmentEntity>>? = null
                    try {
                        val savedTransferId = retryIncomingImagePersistence {
                            databaseProvider.withDbForAddress(address) { db ->
                                val dao = db.imageTransferDao()
                                // Capture the exact pre-write identity so a rejected stale packet cannot
                                // mark a replacement transfer conflicted after cleanup/re-admission.
                                conflictSnapshot = dao.getTransfer(senderNode, fragment.imageId)
                                    ?.takeIf { !it.isOutgoing && it.state == ImageTransferEntity.STATE_IN_PROGRESS }
                                    ?.let { it to dao.getFragments(senderNode, fragment.imageId) }
                                dao.saveTransferWithFragment(transfer, storedFragment)
                            } ?: throw IllegalStateException("No active database for incoming image fragment")
                        }
                        if (savedTransferId == INCOMING_TRANSFER_ADMISSION_REJECTED) {
                            Logger.w {
                                "Rejecting incoming image transfer at admission quota: sender=$senderNode imageId=${fragment.imageId}"
                            }
                            return@withLock
                        }
                    } catch (exception: IllegalArgumentException) {
                        // Only conflict the exact transfer snapshot that rejected this packet.
                        // If cleanup/re-admission replaced it, the stale packet must have no effect.
                        conflictSnapshot?.let { (expectedTransfer, expectedFragments) ->
                            retryIncomingImagePersistence {
                                databaseProvider.withDbForAddress(address) { db ->
                                    db.imageTransferDao().markIncomingTransferConflictIfUnchanged(
                                        expectedTransfer = expectedTransfer,
                                        expectedFragments = expectedFragments,
                                        updatedAt = timestamp,
                                    )
                                } ?: throw IllegalStateException("No active database while recording image conflict")
                            }
                        }
                        Logger.w(exception) {
                            "Conflicting image fragment for sender=$senderNode imageId=${fragment.imageId}"
                        }
                        terminalConflict = true
                    }

                    if (!terminalConflict) {
                        // Re-read durable state even when this packet was a duplicate: a previous
                        // attempt may have stored it but failed while assembling/publishing.
                        val persistedTransfer = retryIncomingImagePersistence {
                            databaseProvider.withDbForAddress(address) { db ->
                                db.imageTransferDao().getTransfer(senderNode, fragment.imageId)
                            } ?: throw IllegalStateException("No active database while checking incoming image")
                        } ?: return@withLock
                        if (persistedTransfer.state == ImageTransferEntity.STATE_IN_PROGRESS) {
                            val completed = tryCompleteIncomingTransfer(address, senderNode, fragment.imageId)
                            if (!completed) {
                                scheduleIncomingRecovery(
                                    session = session,
                                    senderNode = senderNode,
                                    imageId = fragment.imageId,
                                    observedAt = persistedTransfer.lastFragmentAt,
                                )
                            }
                        }
                    }
                }
            }
        } finally {
            releaseIncomingFragmentPersistence(pendingIncomingFragments, persistenceKey)
        }
    }

    /** Handles only a response correlated to the exact outstanding request for this incoming transfer. */
    private suspend fun handleRecoveryResponse(
        payload: ByteArray,
        address: String,
        responderNode: Long,
        contactKey: String,
    ) {
        val response = try {
            ImageTransferProtocol.decodeRecoveryResponse(payload)
        } catch (exception: IllegalArgumentException) {
            Logger.w(exception) { "Dropping malformed image recovery response" }
            return
        }
        val session = radioInterfaceService.activeSession.value?.takeIf { it.address == address } ?: return
        if (!radioInterfaceService.isSessionActive(session)) return

        val transfer = retryIncomingImagePersistence {
            databaseProvider.withDbForAddress(address) { db ->
                db.imageTransferDao().getTransfer(responderNode, response.imageId)
            }
        } ?: return
        if (transfer.isOutgoing || transfer.state != ImageTransferEntity.STATE_IN_PROGRESS ||
            transfer.imageCrc32 != response.imageCrc32 ||
            transfer.fragmentCount != response.fragmentCount ||
            !isRecoveryRequestOnTransferChannel(contactKey, transfer.contactKey)
        ) return

        val decision = incomingRecoveryResponseDecision(
            response = response,
            currentRound = transfer.recoveryRound,
            currentMask = transfer.requestedMask,
        ) ?: return
        val reconciled = retryIncomingImagePersistence {
            databaseProvider.withDbForAddress(address) { db ->
                db.imageTransferDao().reconcileIncomingRecoveryResponse(
                    senderNode = responderNode,
                    imageId = response.imageId,
                    expectedImageCrc32 = response.imageCrc32,
                    expectedFragmentCount = response.fragmentCount,
                    expectedRound = response.requestedRound,
                    expectedMask = response.requestedMask,
                    reconciledRound = decision.reconciledRound,
                    updatedAt = nowMillis,
                )
            } ?: throw IllegalStateException("No active database while reconciling image recovery response")
        }
        if (reconciled == 1 && decision.shouldRetry) {
            rearmIncomingRecoveryWhenIdle(
                session = session,
                senderNode = responderNode,
                imageId = response.imageId,
                expectedRound = decision.reconciledRound,
                expectedMask = 0,
                observedAt = transfer.lastFragmentAt,
            )
        }
    }

    /** Retries the same bounded recovery flow when a peer does not implement the response type. */
    private fun armIncomingRecoveryResponseTimeout(
        session: RadioSessionContext,
        senderNode: Long,
        imageId: Long,
        round: Int,
        requestedMask: Int,
    ) {
        val sessionScope = radioInterfaceService.sessionScope(session) ?: return
        sessionScope.handledLaunch {
            delay(RECOVERY_RESPONSE_TIMEOUT_MILLIS)
            if (!radioInterfaceService.isSessionActive(session)) return@handledLaunch
            val transfer = retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(session.address) { db ->
                    db.imageTransferDao().getTransfer(senderNode, imageId)
                }
            } ?: return@handledLaunch
            if (!transfer.isOutgoing && transfer.state == ImageTransferEntity.STATE_IN_PROGRESS &&
                transfer.recoveryRound == round && transfer.requestedMask == requestedMask
            ) {
                rearmIncomingRecoveryWhenIdle(
                    session = session,
                    senderNode = senderNode,
                    imageId = imageId,
                    expectedRound = round,
                    expectedMask = requestedMask,
                    observedAt = transfer.lastFragmentAt,
                )
            }
        }
    }

    /** Waits for the current per-transfer worker to release its key, then CAS-checks durable state. */
    private fun rearmIncomingRecoveryWhenIdle(
        session: RadioSessionContext,
        senderNode: Long,
        imageId: Long,
        expectedRound: Int,
        expectedMask: Int,
        observedAt: Long,
    ) {
        val sessionScope = radioInterfaceService.sessionScope(session) ?: return
        val scheduleKey = IncomingRecoveryScheduleKey(
            address = session.address,
            sessionGeneration = session.generation,
            senderNode = senderNode,
            imageId = imageId,
        )
        sessionScope.handledLaunch {
            while (radioInterfaceService.isSessionActive(session) &&
                scheduleKey in scheduledIncomingRecoveries.value
            ) {
                delay(100L)
            }
            if (!radioInterfaceService.isSessionActive(session)) return@handledLaunch
            val latest = retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(session.address) { db ->
                    db.imageTransferDao().getTransfer(senderNode, imageId)
                }
            } ?: return@handledLaunch
            if (!latest.isOutgoing && latest.state == ImageTransferEntity.STATE_IN_PROGRESS &&
                latest.recoveryRound == expectedRound &&
                latest.requestedMask == expectedMask &&
                latest.lastFragmentAt == observedAt
            ) {
                scheduleIncomingRecovery(session, senderNode, imageId, latest.lastFragmentAt)
            }
        }
    }

    /**
     * Rebuilds from durable Room fragments so process restarts and duplicate final packets are safe.
     * Only a fully validated Dither24 image is published; image row and COMPLETE state commit atomically.
     */
    private suspend fun tryCompleteIncomingTransfer(address: String, senderNode: Long, imageId: Long): Boolean {
        val snapshot = retryIncomingImagePersistence {
            databaseProvider.withDbForAddress(address) { db ->
                val transfer = db.imageTransferDao().getTransfer(senderNode, imageId) ?: return@withDbForAddress null
                if (transfer.isOutgoing || transfer.state != ImageTransferEntity.STATE_IN_PROGRESS) {
                    return@withDbForAddress null
                }
                val fragments = db.imageTransferDao().getFragments(senderNode, imageId)
                if (fragments.size != transfer.fragmentCount) return@withDbForAddress null
                transfer to fragments
            } ?: throw IllegalStateException("No active database while assembling incoming image")
        } ?: return false

        val (transfer, fragments) = snapshot
        val ordered = fragments.sortedBy { it.fragmentIndex }
        return try {
            require(ordered.map { it.fragmentIndex } == (0 until transfer.fragmentCount).toList()) {
                "Incoming image fragment indexes are incomplete"
            }
            val rendered = assembleIncomingImage(
                fragments = ordered.map { it.fragmentData },
                fragmentCount = transfer.fragmentCount,
                encodedSize = transfer.encodedSize,
                expectedCrc32 = transfer.imageCrc32,
            )
            val localNode = localNodeNumForImageSession(address) ?: return false
            val image = ImageMessageEntity(
                imageId = transfer.imageId.toInt(),
                contactKey = transfer.contactKey,
                fromNum = transfer.senderNode.toInt(),
                toNum = localNode,
                receivedTime = transfer.lastFragmentAt,
                isOutgoing = false,
                width = rendered.width,
                height = rendered.height,
                imageData = rendered.pixels,
            )
            retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(address) { db ->
                    db.imageTransferDao().completeIncomingTransfer(
                        senderNode = senderNode,
                        imageId = imageId,
                        expectedTransfer = transfer,
                        expectedFragments = ordered,
                        image = image,
                        updatedAt = nowMillis,
                    )
                } ?: throw IllegalStateException("No active database while publishing incoming image")
            }
        } catch (exception: IllegalArgumentException) {
            retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(address) { db ->
                    db.imageTransferDao().markIncomingTransferConflictIfUnchanged(
                        expectedTransfer = transfer,
                        expectedFragments = ordered,
                        updatedAt = nowMillis,
                    )
                } ?: throw IllegalStateException("No active database while recording invalid image")
            }
            Logger.w(exception) { "Rejecting invalid assembled image sender=$senderNode imageId=$imageId" }
            false
        }
    }

    /** Returns a local node number only when it belongs to the currently active radio handshake. */
    private fun localNodeNumForImageSession(address: String): Int? {
        val session = radioInterfaceService.activeSession.value ?: return null
        if (session.address != address || !radioInterfaceService.isSessionActive(session)) return null
        return localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value)
    }

    /** Waits for a quiet incomplete transfer, then broadcasts a bounded recovery request. */
    private fun scheduleIncomingRecovery(
        session: RadioSessionContext,
        senderNode: Long,
        imageId: Long,
        observedAt: Long,
    ) {
        val sessionScope = radioInterfaceService.sessionScope(session) ?: return
        if (!radioInterfaceService.isSessionActive(session)) return
        val address = session.address
        val scheduleKey = IncomingRecoveryScheduleKey(
            address = address,
            sessionGeneration = session.generation,
            senderNode = senderNode,
            imageId = imageId,
        )
        while (true) {
            val current = scheduledIncomingRecoveries.value
            if (scheduleKey in current) return
            if (scheduledIncomingRecoveries.compareAndSet(current, addIncomingRecoverySchedule(current, scheduleKey))) break
        }
        var workerStarted = false
        val worker = sessionScope.handledLaunch(start = CoroutineStart.UNDISPATCHED) {
            workerStarted = true
            // Keep this outside try so finally can compare against the last quiet-period observation.
            var quietObservedAt = observedAt
            try {
                // One worker per transfer. If another fragment arrives during either wait,
                // restart the quiet period instead of creating another timer coroutine.
                var stableTransfer: ImageTransferEntity? = null
                while (stableTransfer == null) {
                    delay(RECOVERY_QUIET_PERIOD_MILLIS)
                    val initial = retryIncomingImagePersistence {
                        databaseProvider.withDbForAddress(address) { db ->
                            db.imageTransferDao().getTransfer(senderNode, imageId)
                        }
                    } ?: return@handledLaunch
                    if (initial.isOutgoing || initial.state != ImageTransferEntity.STATE_IN_PROGRESS ||
                        initial.recoveryRound >= MAX_RECOVERY_ROUNDS
                    ) return@handledLaunch
                    if (initial.lastFragmentAt != quietObservedAt) {
                        quietObservedAt = initial.lastFragmentAt
                        continue
                    }
                    val initialFragments = retryIncomingImagePersistence {
                        databaseProvider.withDbForAddress(address) { db ->
                            db.imageTransferDao().getFragments(senderNode, imageId)
                        }
                    } ?: return@handledLaunch
                    val initialMask = imageMissingFragmentMask(
                        initial.fragmentCount,
                        initialFragments.map { it.fragmentIndex },
                    )
                    if (initialMask == 0) return@handledLaunch

                    delay(Random.nextLong(MIN_RECOVERY_JITTER_MILLIS, MAX_RECOVERY_JITTER_MILLIS + 1))
                    val candidate = retryIncomingImagePersistence {
                        databaseProvider.withDbForAddress(address) { db ->
                            db.imageTransferDao().getTransfer(senderNode, imageId)
                        }
                    } ?: return@handledLaunch
                    if (candidate.isOutgoing || candidate.state != ImageTransferEntity.STATE_IN_PROGRESS ||
                        candidate.recoveryRound >= MAX_RECOVERY_ROUNDS
                    ) return@handledLaunch
                    if (candidate.lastFragmentAt != quietObservedAt) {
                        quietObservedAt = candidate.lastFragmentAt
                        continue
                    }
                    stableTransfer = candidate
                }
                val current = stableTransfer ?: return@handledLaunch
                val currentFragments = retryIncomingImagePersistence {
                    databaseProvider.withDbForAddress(address) { db ->
                        db.imageTransferDao().getFragments(senderNode, imageId)
                    }
                } ?: return@handledLaunch
                val locallyMissingMask = imageMissingFragmentMask(
                    current.fragmentCount,
                    currentFragments.map { it.fragmentIndex },
                )
                val channel = try {
                    imageTransferChannel(current.contactKey)
                } catch (exception: IllegalArgumentException) {
                    Logger.w(exception) { "Cannot resolve channel for image recovery request $imageId" }
                    return@handledLaunch
                }
                // Recovery requests are unauthenticated broadcasts. A peer can forge one with
                // this transfer identity and an arbitrary mask, so never let observations suppress
                // our own recovery; every receiver independently requests its locally missing bits.
                val missingMask = locallyMissingMask
                if (missingMask == 0) return@handledLaunch

                if (!radioInterfaceService.isSessionActive(session)) return@handledLaunch
                val client = radioInterfaceService.clientForSession(session) ?: return@handledLaunch
                val nodeNum = localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value)
                    ?: return@handledLaunch
                val round = current.recoveryRound + 1
                val claimed = retryIncomingImagePersistence {
                    databaseProvider.withDbForAddress(address) { db ->
                        db.imageTransferDao().claimIncomingRecoveryRound(
                            expectedTransfer = current,
                            round = round,
                            requestedMask = missingMask,
                            updatedAt = nowMillis,
                        )
                    } ?: throw IllegalStateException("No active database while claiming incoming recovery round")
                }
                if (claimed == 0) return@handledLaunch

                var dispatchStarted = false
                val paced = try {
                    val requestPayload = ImageTransferProtocol.encodeRecoveryRequest(
                        ImageTransferProtocol.RecoveryRequest(
                            imageId = imageId,
                            targetSenderNode = senderNode,
                            imageCrc32 = current.imageCrc32,
                            fragmentCount = current.fragmentCount,
                            round = round,
                            missingMask = missingMask,
                        ),
                    )
                    val data = Data.Builder().also {
                        it.portnum = PortNum.PRIVATE_APP
                        it.payload = requestPayload.toByteString()
                    }.build()
                    val hopLimit = client.configBundle.value?.configs?.firstNotNullOfOrNull { it.lora }
                        ?.hop_limit?.takeIf { it > 0 } ?: DEFAULT_HOP_LIMIT
                    val packet = MeshPacket.Builder().also {
                        it.from = nodeNum
                        it.to = NodeAddress.NODENUM_BROADCAST
                        it.channel = channel
                        it.id = client.nextPacketId().raw
                        it.want_ack = false
                        it.hop_limit = hopLimit
                        it.decoded = data
                    }.build()
                    imageTransferPacketPacer.withPacedDispatch {
                        val handle = radioInterfaceService.sendPaced(session, packet)
                            ?: return@withPacedDispatch ImageTransferPacedDispatch<PacedMessageHandle>(
                                value = null, admitted = false, dispatched = false,
                            )
                        if (!handle.awaitAdmission()) {
                            return@withPacedDispatch ImageTransferPacedDispatch(
                                value = handle, admitted = false, dispatched = false,
                            )
                        }
                        dispatchStarted = true
                        val dispatched = try {
                            handle.awaitDispatch()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (exception: Exception) {
                            Logger.w(exception) { "Image recovery request dispatch outcome is ambiguous" }
                            true
                        }
                        ImageTransferPacedDispatch(value = handle, admitted = true, dispatched = dispatched)
                    }
                } catch (cancelled: CancellationException) {
                    // Cancellation before dispatch begins is a definite non-send; during dispatch it is ambiguous.
                    if (!dispatchStarted) {
                        releaseIncomingRecoveryClaim(address, current, round, missingMask)
                    }
                    throw cancelled
                } catch (exception: Exception) {
                    // Preparation/admission failures are definite non-sends; after dispatch starts the outcome is ambiguous.
                    if (!dispatchStarted) {
                        releaseIncomingRecoveryClaim(address, current, round, missingMask)
                    } else {
                        Logger.w(exception) { "Image recovery request dispatch failed with ambiguous outcome" }
                    }
                    return@handledLaunch
                }
                val handle = paced.value
                if (!paced.admitted || !paced.dispatched || handle == null) {
                    releaseIncomingRecoveryClaim(address, current, round, missingMask)
                    return@handledLaunch
                }
                try {
                    // A queue receipt is local transport evidence, not confirmation that the sender received the request.
                    val receipt = handle.awaitQueueReceipt()
                    if (isImageRecoveryRequestRetryable(receipt)) {
                        // Explicit rejection means the request was not accepted by the radio; restore this round.
                        releaseIncomingRecoveryClaim(address, current, round, missingMask)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    // An unavailable receipt is ambiguous; keep the round claimed to avoid duplicate requests.
                    Logger.w(exception) { "Image recovery request queue receipt unavailable for imageId=$imageId" }
                }
                // A missing application response (including from an older peer) must not strand
                // the transfer. Retry only if this exact round/mask is still outstanding.
                armIncomingRecoveryResponseTimeout(
                    session = session,
                    senderNode = senderNode,
                    imageId = imageId,
                    round = round,
                    requestedMask = missingMask,
                )
            } finally {
                // Cancellation must not interrupt schedule-key cleanup or the final durable-state
                // check: a newer fragment may have arrived while this worker owned the key.
                withContext(NonCancellable) {
                    scheduledIncomingRecoveries.update { it - scheduleKey }
                    if (radioInterfaceService.isSessionActive(session)) {
                        try {
                            val latest = retryIncomingImagePersistence {
                                databaseProvider.withDbForAddress(address) { db ->
                                    db.imageTransferDao().getTransfer(senderNode, imageId)
                                }
                            }
                            if (latest != null && !latest.isOutgoing &&
                                latest.state == ImageTransferEntity.STATE_IN_PROGRESS &&
                                latest.recoveryRound < MAX_RECOVERY_ROUNDS &&
                                latest.lastFragmentAt != quietObservedAt
                            ) {
                                scheduleIncomingRecovery(session, senderNode, imageId, latest.lastFragmentAt)
                            }
                        } catch (exception: Exception) {
                            Logger.w(exception) {
                                "Unable to re-arm incoming image recovery after worker completion for imageId=$imageId"
                            }
                        }
                    }
                }
            }
        }
        // CoroutineStart.UNDISPATCHED makes this a fallback only if cancellation prevents the body from starting.
        worker.invokeOnCompletion {
            if (!workerStarted) scheduledIncomingRecoveries.update { it - scheduleKey }
        }
    }


    /**
     * Sends a bounded recovery sequence for a fragment rejected before Room admission.
     * Explicit local rejection retries the same protocol round; an ambiguous dispatch advances
     * one round after a delay so the sender can safely re-claim fragments if it saw the request.
     * A positive local queue receipt ends the sequence: it is not a remote delivery ACK.
     */
    private fun scheduleRejectedIncomingRecovery(session: RadioSessionContext, hint: IncomingRecoveryHint) {
        val sessionScope = radioInterfaceService.sessionScope(session)
        if (sessionScope == null || !radioInterfaceService.isSessionActive(session)) {
            // Hints are bound to one session generation; a closed session can never consume them.
            removeIncomingRecoveryHintIfUnchanged(pendingIncomingRecoveryHints, hint)
            return
        }
        val scheduleKey = IncomingRecoveryScheduleKey(
            address = hint.key.address,
            sessionGeneration = hint.key.sessionGeneration,
            senderNode = hint.key.senderNode,
            imageId = hint.key.imageId,
        )
        while (true) {
            val current = scheduledIncomingRecoveries.value
            if (scheduleKey in current) return
            if (scheduledIncomingRecoveries.compareAndSet(current, addIncomingRecoverySchedule(current, scheduleKey))) break
        }
        var workerStarted = false
        val worker = sessionScope.handledLaunch(start = CoroutineStart.UNDISPATCHED) {
            workerStarted = true
            var retainHintForRetry = false
            try {
                delay(RECOVERY_QUIET_PERIOD_MILLIS)
                delay(Random.nextLong(MIN_RECOVERY_JITTER_MILLIS, MAX_RECOVERY_JITTER_MILLIS + 1))
                if (!radioInterfaceService.isSessionActive(session) ||
                    pendingIncomingRecoveryHints.value[hint.key] != hint
                ) return@handledLaunch
                val channel = try {
                    imageTransferChannel(hint.contactKey)
                } catch (exception: IllegalArgumentException) {
                    // Invalid contact keys are permanent: retrying this hint cannot repair them.
                    Logger.w(exception) { "Cannot resolve channel for rejected image recovery hint ${hint.key.imageId}" }
                    return@handledLaunch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    // Preserve the bounded hint. A later fragment for this transfer can re-arm it.
                    retainHintForRetry = true
                    Logger.w(exception) {
                        "Temporary channel resolution failure for rejected image recovery hint ${hint.key.imageId}"
                    }
                    return@handledLaunch
                }
                var round = 1
                var attemptsInRound = 0
                var completed = false
                while (round <= MAX_RECOVERY_ROUNDS && !completed &&
                    radioInterfaceService.isSessionActive(session) &&
                    pendingIncomingRecoveryHints.value[hint.key] == hint
                ) {
                    var client = radioInterfaceService.clientForSession(session)
                    var nodeNum = localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value)
                    while (
                        incomingRecoveryReadinessDecision(
                            sessionActive = radioInterfaceService.isSessionActive(session),
                            clientAvailable = client != null,
                            identityAvailable = nodeNum != null,
                        ) == IncomingRecoveryReadinessDecision.WAIT &&
                        pendingIncomingRecoveryHints.value[hint.key] == hint
                    ) {
                        delay(RECOVERY_READINESS_POLL_MILLIS)
                        client = radioInterfaceService.clientForSession(session)
                        nodeNum = localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value)
                    }
                    if (!radioInterfaceService.isSessionActive(session) ||
                        pendingIncomingRecoveryHints.value[hint.key] != hint
                    ) return@handledLaunch
                    val readyClient = client ?: return@handledLaunch
                    val readyNodeNum = nodeNum ?: return@handledLaunch
                    val request = recoveryRequestForRejectedIncomingFragment(
                        IncomingFragmentPersistenceKey(
                            address = hint.key.address,
                            senderNode = hint.key.senderNode,
                            imageId = hint.key.imageId,
                            fragmentIndex = 0,
                            fragmentCount = hint.fragmentCount,
                            encodedSize = hint.encodedSize,
                            imageCrc32 = hint.imageCrc32,
                            contactKey = hint.contactKey,
                            fragmentData = emptyList(),
                        ),
                        round = round,
                    )
                    val payload = ImageTransferProtocol.encodeRecoveryRequest(request)
                    val data = Data.Builder().also {
                        it.portnum = PortNum.PRIVATE_APP
                        it.payload = payload.toByteString()
                    }.build()
                    val hopLimit = readyClient.configBundle.value?.configs?.firstNotNullOfOrNull { it.lora }
                        ?.hop_limit?.takeIf { it > 0 } ?: DEFAULT_HOP_LIMIT
                    val packet = MeshPacket.Builder().also {
                        it.from = readyNodeNum
                        it.to = NodeAddress.NODENUM_BROADCAST
                        it.channel = channel
                        it.id = readyClient.nextPacketId().raw
                        it.want_ack = false
                        it.hop_limit = hopLimit
                        it.decoded = data
                    }.build()
                    var dispatchStarted = false
                    val outcome = try {
                        val paced = imageTransferPacketPacer.withPacedDispatch {
                            val handle = radioInterfaceService.sendPaced(session, packet)
                                ?: return@withPacedDispatch ImageTransferPacedDispatch<PacedMessageHandle>(
                                    value = null, admitted = false, dispatched = false,
                                )
                            if (!handle.awaitAdmission()) {
                                return@withPacedDispatch ImageTransferPacedDispatch(
                                    value = handle, admitted = false, dispatched = false,
                                )
                            }
                            dispatchStarted = true
                            val dispatched = try {
                                handle.awaitDispatch()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (exception: Exception) {
                                Logger.w(exception) { "Rejected image recovery hint dispatch outcome is ambiguous" }
                                true
                            }
                            ImageTransferPacedDispatch(value = handle, admitted = true, dispatched = dispatched)
                        }
                        val handle = paced.value
                        if (!paced.admitted || !paced.dispatched || handle == null) {
                            IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT
                        } else {
                            try {
                                val receipt = handle.awaitQueueReceipt()
                                if (isImageRecoveryRequestRetryable(receipt)) {
                                    IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT
                                } else {
                                    IncomingRecoveryHintDispatchOutcome.ACCEPTED
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (exception: Exception) {
                                Logger.w(exception) { "Incoming image recovery hint receipt unavailable" }
                                IncomingRecoveryHintDispatchOutcome.AMBIGUOUS
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (exception: Exception) {
                        Logger.w(exception) { "Unable to dispatch rejected incoming image recovery hint" }
                        if (dispatchStarted) IncomingRecoveryHintDispatchOutcome.AMBIGUOUS
                        else IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT
                    }
                    attemptsInRound++
                    when (incomingRecoveryHintRetryDecision(round, attemptsInRound, outcome)) {
                        IncomingRecoveryHintRetryDecision.RETRY_SAME_ROUND -> {
                            delay(REJECTED_RECOVERY_RETRY_DELAY_MILLIS)
                        }
                        IncomingRecoveryHintRetryDecision.ADVANCE_ROUND -> {
                            round++
                            attemptsInRound = 0
                            delay(AMBIGUOUS_RECOVERY_RETRY_DELAY_MILLIS)
                        }
                        IncomingRecoveryHintRetryDecision.STOP -> completed = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                Logger.w(exception) { "Rejected incoming image recovery sequence failed" }
            } finally {
                if (!retainHintForRetry) {
                    removeIncomingRecoveryHintIfUnchanged(pendingIncomingRecoveryHints, hint)
                }
                scheduledIncomingRecoveries.update { it - scheduleKey }
            }
        }
        worker.invokeOnCompletion {
            if (!workerStarted) scheduledIncomingRecoveries.update { it - scheduleKey }
        }
    }

    /** Responds to valid requests, including explicit rejection when the transfer cannot be served. */
    private suspend fun handleRecoveryRequest(
        payload: ByteArray,
        address: String,
        requesterNode: Long,
        contactKey: String,
    ) {
        val request = try {
            ImageTransferProtocol.decodeRecoveryRequest(payload)
        } catch (exception: IllegalArgumentException) {
            Logger.w(exception) { "Dropping malformed image recovery request" }
            return
        }
        val session = radioInterfaceService.activeSession.value?.takeIf { it.address == address } ?: return
        if (!radioInterfaceService.isSessionActive(session)) return
        val nodeNum = localNodeNumForImageSession(address) ?: return
        val senderNode = nodeNum.toLong() and UINT32_MAX
        if (request.targetSenderNode != senderNode) return
        val requestChannel = try {
            imageTransferChannel(contactKey)
        } catch (exception: IllegalArgumentException) {
            Logger.w(exception) { "Cannot resolve channel for image recovery request" }
            return
        }
        val transfer = retryIncomingImagePersistence {
            databaseProvider.withDbForAddress(address) { db ->
                db.imageTransferDao().getTransfer(senderNode, request.imageId)
            }
        }
        if (transfer == null || !transfer.isOutgoing ||
            transfer.state != ImageTransferEntity.STATE_IN_PROGRESS ||
            transfer.imageCrc32 != request.imageCrc32 || transfer.fragmentCount != request.fragmentCount
        ) {
            sendRecoveryResponse(
                session = session,
                requesterNode = requesterNode,
                channel = requestChannel,
                response = recoveryResponseForClaim(
                    request,
                    RecoveryFragmentClaimResult(
                        status = RecoveryFragmentClaimStatus.REJECTED,
                        latestRound = null,
                        requestedMask = request.missingMask,
                        acceptedMask = 0,
                    ),
                ),
            )
            return
        }
        if (!isRecoveryRequestOnTransferChannel(contactKey, transfer.contactKey)) {
            Logger.w {
                "Rejecting image recovery request received on a different channel for imageId=${request.imageId}"
            }
            sendRecoveryResponse(
                session = session,
                requesterNode = requesterNode,
                channel = requestChannel,
                response = recoveryResponseForClaim(
                    request,
                    RecoveryFragmentClaimResult(
                        status = RecoveryFragmentClaimStatus.REJECTED,
                        latestRound = null,
                        requestedMask = request.missingMask,
                        acceptedMask = 0,
                    ),
                ),
            )
            return
        }

        val claimResult = retryIncomingImagePersistence {
            databaseProvider.withDbForAddress(address) { db ->
                db.imageTransferDao().claimRecoveryFragmentsWithResult(
                    senderNode = senderNode,
                    imageId = request.imageId,
                    requesterNode = requesterNode,
                    round = request.round,
                    requestedMask = request.missingMask,
                    updatedAt = nowMillis,
                )
            } ?: throw IllegalStateException("No active database while claiming requested recovery fragments")
        }
        // This is an application-level response to the durable DAO decision, not a delivery ACK.
        // Send it before fragment dispatch so the requester can reconcile its round independently.
        sendRecoveryResponse(
            session = session,
            requesterNode = requesterNode,
            channel = requestChannel,
            response = recoveryResponseForClaim(request, claimResult),
        )
        if (claimResult.status != RecoveryFragmentClaimStatus.ACCEPTED) return
        dispatchClaimedRecoveryFragments(
            session = session,
            transfer = transfer,
            requesterNode = requesterNode,
            round = request.round,
            requestedMask = claimResult.acceptedMask,
            channel = requestChannel,
        )
    }

    /** Replays durable, not-yet-dispatched recovery claims after a process or session restart. */
    private suspend fun dispatchClaimedRecoveryFragments(
        session: RadioSessionContext,
        transfer: ImageTransferEntity,
        requesterNode: Long,
        round: Int,
        requestedMask: Int,
        channel: Int,
    ) {
        val address = session.address
        val senderNode = transfer.senderNode
        val nodeNum = localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value) ?: return

        val client = radioInterfaceService.clientForSession(session) ?: return
        val indices = imageRecoveryFragmentIndices(requestedMask, transfer.fragmentCount)
        var unsentMask = requestedMask
        try {
            val fragments = retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(address) { db ->
                    indices.mapNotNull { index ->
                        db.imageTransferDao().getFragment(senderNode, transfer.imageId, index)
                    }
                }
            } ?: return
            // The DAO claims only bits backed by durable fragment rows. If a row disappears between
            // claim and read, release the whole unsent batch rather than consuming the recovery round.
            if (fragments.size != indices.size) return

            val hopLimit = client.configBundle.value?.configs?.firstNotNullOfOrNull { it.lora }
                ?.hop_limit?.takeIf { it > 0 } ?: DEFAULT_HOP_LIMIT

            for (fragment in fragments) {
                val fragmentBit = 1 shl fragment.fragmentIndex
                if (!radioInterfaceService.isSessionActive(session)) return
                val encoded = try {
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
                } catch (exception: IllegalArgumentException) {
                    Logger.e(exception) { "Stored recovery fragment is invalid" }
                    return
                }
                val data = Data.Builder().also {
                    it.portnum = PortNum.PRIVATE_APP
                    it.payload = encoded.toByteString()
                }.build()
                val outgoing = MeshPacket.Builder().also {
                    it.from = nodeNum
                    it.to = NodeAddress.NODENUM_BROADCAST
                    it.channel = channel
                    it.id = client.nextPacketId().raw
                    it.want_ack = false
                    it.hop_limit = hopLimit
                    it.decoded = data
                }.build()

                var dispatchStarted = false
                val paced = try {
                    imageTransferPacketPacer.withPacedDispatch {
                        val handle = radioInterfaceService.sendPaced(session, outgoing)
                            ?: return@withPacedDispatch ImageTransferPacedDispatch<PacedMessageHandle>(
                                value = null, admitted = false, dispatched = false,
                            )
                        if (!handle.awaitAdmission()) {
                            return@withPacedDispatch ImageTransferPacedDispatch(
                                value = handle, admitted = false, dispatched = false,
                            )
                        }
                        dispatchStarted = true
                        val dispatched = try {
                            handle.awaitDispatch()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (exception: Exception) {
                            Logger.w(exception) { "Recovery fragment dispatch outcome is ambiguous" }
                            true
                        }
                        ImageTransferPacedDispatch(value = handle, admitted = true, dispatched = dispatched)
                    }
                } catch (cancelled: CancellationException) {
                    // Once awaitDispatch starts, cancellation is ambiguous: keep this bit claimed.
                    if (dispatchStarted) unsentMask = unsentMask and fragmentBit.inv()
                    throw cancelled
                } catch (exception: Exception) {
                    // A failure after dispatch begins has an ambiguous outcome; never resend that fragment.
                    if (dispatchStarted) unsentMask = unsentMask and fragmentBit.inv()
                    Logger.w(exception) { "Recovery fragment dispatch failed; releasing only definitely unsent fragments" }
                    return
                }
                val handle = paced.value
                if (handle == null || !paced.admitted || !paced.dispatched) return

                // Dispatch was confirmed (or ambiguous exception was conservatively treated as sent).
                // Only the still-unsent suffix is eligible for rollback if the session stops.
                // Persist the aggregate budget before awaiting the local queue receipt. An explicit
                // negative receipt below is the only outcome that releases this durable charge.
                retryIncomingImagePersistence {
                    databaseProvider.withDbForAddress(address) { db ->
                        db.imageTransferDao().markRecoveryFragmentDispatched(
                            senderNode = senderNode,
                            imageId = transfer.imageId,
                            requesterNode = requesterNode,
                            round = round,
                            fragmentBit = fragmentBit,
                            updatedAt = nowMillis,
                        )
                    } ?: throw IllegalStateException("No active database while recording recovery dispatch")
                }
                unsentMask = unsentMask and fragmentBit.inv()
                try {
                    // Queue receipts are local transport information, never remote delivery acknowledgements.
                    val receipt = handle.awaitQueueReceipt()
                    if (isImageRecoveryFragmentRetryable(receipt)) {
                        // Explicit local rejection means this fragment was not accepted by the radio.
                        // Release its reservation so a repeated request in this round can retry it.
                        unsentMask = unsentMask or fragmentBit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    // An unavailable receipt is ambiguous; keep the reservation to avoid blind duplicates.
                    Logger.w(exception) { "Recovery fragment queue receipt unavailable" }
                }
            }
        } finally {
            releaseRecoveryFragments(address, senderNode, transfer.imageId, requesterNode, round, unsentMask)
        }
    }

    /** Sends a unicast application response on the channel where the request arrived. */
    private suspend fun sendRecoveryResponse(
        session: RadioSessionContext,
        requesterNode: Long,
        channel: Int,
        response: ImageTransferProtocol.RecoveryResponse,
    ) {
        if (!radioInterfaceService.isSessionActive(session)) return
        val client = radioInterfaceService.clientForSession(session) ?: return
        val nodeNum = localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value) ?: return
        try {
            val data = Data.Builder().also {
                it.portnum = PortNum.PRIVATE_APP
                it.payload = ImageTransferProtocol.encodeRecoveryResponse(response).toByteString()
            }.build()
            val hopLimit = client.configBundle.value?.configs?.firstNotNullOfOrNull { it.lora }
                ?.hop_limit?.takeIf { it > 0 } ?: DEFAULT_HOP_LIMIT
            val packet = MeshPacket.Builder().also {
                it.from = nodeNum
                it.to = requesterNode.toInt()
                it.channel = channel
                it.id = client.nextPacketId().raw
                it.want_ack = false
                it.hop_limit = hopLimit
                it.decoded = data
            }.build()
            val paced = imageTransferPacketPacer.withPacedDispatch {
                val handle = radioInterfaceService.sendPaced(session, packet)
                    ?: return@withPacedDispatch ImageTransferPacedDispatch<PacedMessageHandle>(
                        value = null, admitted = false, dispatched = false,
                    )
                if (!handle.awaitAdmission()) {
                    return@withPacedDispatch ImageTransferPacedDispatch(
                        value = handle, admitted = false, dispatched = false,
                    )
                }
                val dispatched = try {
                    handle.awaitDispatch()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    Logger.w(exception) { "Recovery response dispatch outcome is ambiguous" }
                    true
                }
                ImageTransferPacedDispatch(value = handle, admitted = true, dispatched = dispatched)
            }
            val handle = paced.value
            if (handle == null || !paced.admitted || !paced.dispatched) return
            try {
                val receipt = handle.awaitQueueReceipt()
                if (isImageRecoveryRequestRetryable(receipt)) {
                    Logger.w { "Recovery response was rejected by the local radio queue" }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                Logger.w(exception) { "Recovery response queue receipt unavailable" }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            Logger.w(exception) { "Unable to send image recovery response to requester=$requesterNode" }
        }
    }

    /** Releases only unsent outgoing recovery bits; a stale round cannot clear a newer request mask. */
    private suspend fun releaseRecoveryFragments(
        address: String,
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        unsentMask: Int,
    ) {
        if (unsentMask == 0) return
        withContext(NonCancellable) {
            retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(address) { db ->
                    db.imageTransferDao().releaseRecoveryFragments(
                        senderNode = senderNode,
                        imageId = imageId,
                        requesterNode = requesterNode,
                        round = round,
                        releasedMask = unsentMask,
                        updatedAt = nowMillis,
                    )
                } ?: throw IllegalStateException("No active database while releasing unsent recovery fragments")
            }
        }
    }

    /** Rolls back only the exact reservation whose packet was definitely not dispatched. */
    private suspend fun releaseIncomingRecoveryClaim(
        address: String,
        expectedTransfer: ImageTransferEntity,
        round: Int,
        missingMask: Int,
    ) {
        withContext(NonCancellable) {
            retryIncomingImagePersistence {
                databaseProvider.withDbForAddress(address) { db ->
                    db.imageTransferDao().releaseIncomingRecoveryRound(
                        expectedTransfer = expectedTransfer,
                        round = round,
                        requestedMask = missingMask,
                        previousRound = round - 1,
                        updatedAt = nowMillis,
                    )
                } ?: throw IllegalStateException("No active database while releasing incoming recovery round")
            }
        }
    }

    internal data class IncomingRecoveryScheduleKey(
        val address: String,
        val sessionGeneration: Long,
        val senderNode: Long,
        val imageId: Long,
    )

    private fun ByteArray.isRecoveryRequestEnvelope(): Boolean =
        size >= 4 &&
            (this[0].toInt() and 0xFF) == MAGIC_0 &&
            (this[1].toInt() and 0xFF) == MAGIC_1 &&
            (this[2].toInt() and 0xFF) == ImageTransferProtocol.VERSION &&
            (this[3].toInt() and 0xFF) == ImageTransferProtocol.RECOVERY_REQUEST_TYPE

    private fun ByteArray.isRecoveryResponseEnvelope(): Boolean =
        size >= 4 &&
            (this[0].toInt() and 0xFF) == MAGIC_0 &&
            (this[1].toInt() and 0xFF) == MAGIC_1 &&
            (this[2].toInt() and 0xFF) == ImageTransferProtocol.VERSION &&
            (this[3].toInt() and 0xFF) == ImageTransferProtocol.RECOVERY_RESPONSE_TYPE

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
        const val DEFAULT_HOP_LIMIT = 3
        const val RECOVERY_QUIET_PERIOD_MILLIS = 60_000L
        const val MIN_RECOVERY_JITTER_MILLIS = 5_000L
        const val MAX_RECOVERY_JITTER_MILLIS = 15_000L
        const val MAX_RECOVERY_ROUNDS = 3
        const val REJECTED_RECOVERY_RETRY_DELAY_MILLIS = 5_000L
        const val AMBIGUOUS_RECOVERY_RETRY_DELAY_MILLIS = 60_000L
        const val RECOVERY_RESPONSE_TIMEOUT_MILLIS = 60_000L
        const val RECOVERY_READINESS_POLL_MILLIS = 1_000L
        const val TRANSFER_RETENTION_MILLIS = 24L * 60 * 60 * 1_000
        const val TRANSFER_CLEANUP_INTERVAL_MILLIS = 60L * 60 * 1_000
    }
}

/** Identity for one exact packet being persisted; timestamps are intentionally excluded. */
internal data class IncomingFragmentPersistenceKey(
    val address: String,
    val senderNode: Long,
    val imageId: Long,
    val fragmentIndex: Int,
    val fragmentCount: Int,
    val encodedSize: Int,
    val imageCrc32: Long,
    val contactKey: String,
    val fragmentData: List<Byte>,
)

/** Builds a bounded full-transfer recovery hint when admission rejects a fragment before Room can record it. */
internal fun recoveryRequestForRejectedIncomingFragment(
    rejected: IncomingFragmentPersistenceKey,
    round: Int,
): ImageTransferProtocol.RecoveryRequest {
    val request = ImageTransferProtocol.RecoveryRequest(
        imageId = rejected.imageId,
        targetSenderNode = rejected.senderNode,
        imageCrc32 = rejected.imageCrc32,
        fragmentCount = rejected.fragmentCount,
        round = round,
        missingMask = (1 shl rejected.fragmentCount) - 1,
    )
    ImageTransferProtocol.encodeRecoveryRequest(request)
    return request
}


internal data class IncomingRecoveryResponseDecision(
    val reconciledRound: Int,
    val shouldRetry: Boolean,
)

/** Accepts only a response for the exact outstanding request and reconciles sender round state. */
internal fun incomingRecoveryResponseDecision(
    response: ImageTransferProtocol.RecoveryResponse,
    currentRound: Int,
    currentMask: Int,
): IncomingRecoveryResponseDecision? {
    if (currentMask == 0 ||
        response.requestedRound != currentRound ||
        response.requestedMask != currentMask ||
        response.latestRound !in 0..3
    ) return null

    return when (response.status) {
        ImageTransferProtocol.RecoveryResponseStatus.ACCEPTED,
        ImageTransferProtocol.RecoveryResponseStatus.DUPLICATE,
        -> if (response.latestRound == response.requestedRound) {
            IncomingRecoveryResponseDecision(response.requestedRound, shouldRetry = true)
        } else {
            null
        }

        ImageTransferProtocol.RecoveryResponseStatus.STALE_ROUND ->
            if (response.latestRound > response.requestedRound) {
                IncomingRecoveryResponseDecision(response.latestRound, shouldRetry = true)
            } else {
                null
            }

        ImageTransferProtocol.RecoveryResponseStatus.FUTURE_ROUND ->
            if (response.latestRound < response.requestedRound - 1) {
                IncomingRecoveryResponseDecision(response.latestRound, shouldRetry = true)
            } else {
                null
            }

        ImageTransferProtocol.RecoveryResponseStatus.REJECTED ->
            IncomingRecoveryResponseDecision(response.requestedRound, shouldRetry = false)
    }
}

internal enum class IncomingRecoveryReadinessDecision {
    READY,
    WAIT,
    STOP,
}

/** Wait only for readiness inside the same admitted radio session. */
internal fun incomingRecoveryReadinessDecision(
    sessionActive: Boolean,
    clientAvailable: Boolean,
    identityAvailable: Boolean,
): IncomingRecoveryReadinessDecision = when {
    !sessionActive -> IncomingRecoveryReadinessDecision.STOP
    clientAvailable && identityAvailable -> IncomingRecoveryReadinessDecision.READY
    else -> IncomingRecoveryReadinessDecision.WAIT
}

internal enum class IncomingRecoveryHintDispatchOutcome {
    ACCEPTED,
    DEFINITELY_NOT_SENT,
    AMBIGUOUS,
}

internal enum class IncomingRecoveryHintRetryDecision {
    RETRY_SAME_ROUND,
    ADVANCE_ROUND,
    STOP,
}

/** Keeps explicit local rejections in-round; only ambiguous sends consume a new wire round. */
internal fun incomingRecoveryHintRetryDecision(
    round: Int,
    attemptsInRound: Int,
    outcome: IncomingRecoveryHintDispatchOutcome,
    maxRounds: Int = 3,
    maxAttemptsPerRound: Int = 3,
): IncomingRecoveryHintRetryDecision {
    require(maxRounds > 0)
    require(maxAttemptsPerRound > 0)
    require(round in 1..maxRounds)
    require(attemptsInRound > 0)
    return when (outcome) {
        IncomingRecoveryHintDispatchOutcome.ACCEPTED -> IncomingRecoveryHintRetryDecision.STOP
        IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT ->
            if (attemptsInRound < maxAttemptsPerRound) IncomingRecoveryHintRetryDecision.RETRY_SAME_ROUND
            else IncomingRecoveryHintRetryDecision.STOP
        IncomingRecoveryHintDispatchOutcome.AMBIGUOUS ->
            if (round < maxRounds) IncomingRecoveryHintRetryDecision.ADVANCE_ROUND
            else IncomingRecoveryHintRetryDecision.STOP
    }
}

/** Stable identity for one rejected transfer hint, independent of fragment index. */
internal data class IncomingRecoveryHintKey(
    val address: String,
    val sessionGeneration: Long,
    val senderNode: Long,
    val imageId: Long,
)

internal data class IncomingRecoveryHint(
    val key: IncomingRecoveryHintKey,
    val fragmentCount: Int,
    val encodedSize: Int,
    val imageCrc32: Long,
    val contactKey: String,
)

internal enum class IncomingRecoveryHintAdmission {
    RESERVED,
    DUPLICATE,
    CONFLICT,
    REJECTED,
}

/**
 * Retains only a bounded transfer identity when a packet cannot enter the persistence queue.
 * Fragments from the same transfer coalesce; conflicting transfer metadata never replaces
 * the first hint, and a full registry drops the hint rather than growing memory without bound.
 */
internal fun reserveIncomingRecoveryHint(
    pending: MutableStateFlow<Map<IncomingRecoveryHintKey, IncomingRecoveryHint>>,
    hint: IncomingRecoveryHint,
    maxPendingTransfers: Int = MAX_PENDING_INCOMING_RECOVERY_HINTS,
): IncomingRecoveryHintAdmission {
    require(maxPendingTransfers > 0)
    while (true) {
        val current = pending.value
        val existing = current[hint.key]
        if (existing != null) {
            return if (existing == hint) {
                IncomingRecoveryHintAdmission.DUPLICATE
            } else {
                IncomingRecoveryHintAdmission.CONFLICT
            }
        }
        if (current.size >= maxPendingTransfers) return IncomingRecoveryHintAdmission.REJECTED
        if (pending.compareAndSet(current, current + (hint.key to hint))) {
            return IncomingRecoveryHintAdmission.RESERVED
        }
    }
}


/** Removes only the exact hint owned by a completed worker, never a newer replacement. */
internal fun removeIncomingRecoveryHintIfUnchanged(
    pending: MutableStateFlow<Map<IncomingRecoveryHintKey, IncomingRecoveryHint>>,
    expected: IncomingRecoveryHint,
) {
    while (true) {
        val current = pending.value
        if (current[expected.key] != expected) return
        if (pending.compareAndSet(current, current - expected.key)) return
    }
}

private const val MAX_PENDING_INCOMING_RECOVERY_HINTS = 32
private const val MAX_PENDING_INCOMING_FRAGMENTS = 128
private const val MAX_PENDING_INCOMING_FRAGMENT_BYTES = 24 * 1024

internal enum class IncomingFragmentAdmission {
    RESERVED,
    DUPLICATE,
    REJECTED,
}

/**
 * Atomically bounds queued packet count and retained fragment bytes before a persistence job
 * is created. Exact duplicates do not consume another reservation; conflicting packets do.
 */
internal fun reserveIncomingFragmentPersistence(
    pending: MutableStateFlow<Set<IncomingFragmentPersistenceKey>>,
    key: IncomingFragmentPersistenceKey,
    maxPendingFragments: Int = MAX_PENDING_INCOMING_FRAGMENTS,
    maxPendingBytes: Int = MAX_PENDING_INCOMING_FRAGMENT_BYTES,
): IncomingFragmentAdmission {
    require(maxPendingFragments > 0)
    require(maxPendingBytes > 0)
    while (true) {
        val current = pending.value
        if (key in current) return IncomingFragmentAdmission.DUPLICATE
        val retainedBytes = current.sumOf { it.fragmentData.size }
        if (current.size >= maxPendingFragments || key.fragmentData.size > maxPendingBytes - retainedBytes) {
            return IncomingFragmentAdmission.REJECTED
        }
        if (pending.compareAndSet(current, current + key)) return IncomingFragmentAdmission.RESERVED
    }
}

/** Compatibility helper for tests that exercise exact-packet coalescing without capacity limits. */
internal fun claimIncomingFragmentPersistence(
    pending: MutableStateFlow<Set<IncomingFragmentPersistenceKey>>,
    key: IncomingFragmentPersistenceKey,
): Boolean = reserveIncomingFragmentPersistence(
    pending = pending,
    key = key,
    maxPendingFragments = Int.MAX_VALUE,
    maxPendingBytes = Int.MAX_VALUE,
) == IncomingFragmentAdmission.RESERVED

/** Releases a packet reservation after persistence succeeds, fails terminally, or its session ends. */
internal fun releaseIncomingFragmentPersistence(
    pending: MutableStateFlow<Set<IncomingFragmentPersistenceKey>>,
    key: IncomingFragmentPersistenceKey,
) {
    pending.update { it - key }
}

/** Adds one recovery timer identity without creating duplicates across radio reconnects. */
internal fun addIncomingRecoverySchedule(
    scheduled: Set<ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey>,
    key: ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey,
): Set<ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey> = scheduled + key

/** Retries transient Room/database-switch failures without swallowing cancellation or protocol conflicts. */
internal suspend fun <T> retryIncomingImagePersistence(
    retryDelayMillis: Long = 250L,
    maxRetryDelayMillis: Long = 4_000L,
    maxAttempts: Int = 5,
    operation: suspend () -> T,
): T {
    require(retryDelayMillis >= 0)
    require(maxRetryDelayMillis >= 0)
    require(maxAttempts > 0)

    var currentDelayMillis = retryDelayMillis
    repeat(maxAttempts) { attempt ->
        try {
            return operation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (invalid: IllegalArgumentException) {
            throw invalid
        } catch (failure: Exception) {
            if (attempt == maxAttempts - 1) throw failure
            delay(currentDelayMillis)
            currentDelayMillis = (currentDelayMillis * 2).coerceAtMost(maxRetryDelayMillis)
        }
    }
    error("Unreachable persistence retry state")
}

/**
 * Keeps an in-memory incoming packet alive across temporary database outages while its radio
 * session remains active. The operation must release its own locks before this helper backs off.
 */
internal suspend fun <T> retryIncomingImagePersistenceWhileActive(
    retryDelayMillis: Long = 5_000L,
    isActive: () -> Boolean,
    operation: suspend () -> T,
): T {
    require(retryDelayMillis >= 0)
    while (isActive()) {
        try {
            return operation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (invalid: IllegalArgumentException) {
            throw invalid
        } catch (_: Exception) {
            delay(retryDelayMillis)
        }
    }
    throw CancellationException("Radio session ended before incoming image persistence completed")
}

/** Maps the durable DAO decision into the application-level wire response. */
internal fun recoveryResponseForClaim(
    request: ImageTransferProtocol.RecoveryRequest,
    claim: RecoveryFragmentClaimResult,
): ImageTransferProtocol.RecoveryResponse {
    val status = when (claim.status) {
        RecoveryFragmentClaimStatus.ACCEPTED -> ImageTransferProtocol.RecoveryResponseStatus.ACCEPTED
        RecoveryFragmentClaimStatus.DUPLICATE -> ImageTransferProtocol.RecoveryResponseStatus.DUPLICATE
        RecoveryFragmentClaimStatus.STALE_ROUND -> ImageTransferProtocol.RecoveryResponseStatus.STALE_ROUND
        RecoveryFragmentClaimStatus.FUTURE_ROUND -> ImageTransferProtocol.RecoveryResponseStatus.FUTURE_ROUND
        RecoveryFragmentClaimStatus.REJECTED -> ImageTransferProtocol.RecoveryResponseStatus.REJECTED
    }
    return ImageTransferProtocol.RecoveryResponse(
        imageId = request.imageId,
        imageCrc32 = request.imageCrc32,
        fragmentCount = request.fragmentCount,
        requestedRound = request.round,
        latestRound = claim.latestRound ?: 0,
        status = status,
        requestedMask = request.missingMask,
        acceptedMask = if (claim.status == RecoveryFragmentClaimStatus.ACCEPTED) claim.acceptedMask else 0,
    )
}

/** Expands a validated missing-fragment bitmask in deterministic wire-index order. */
internal fun imageRecoveryFragmentIndices(missingMask: Int, fragmentCount: Int): List<Int> {
    require(fragmentCount in 1..ImageTransferProtocol.MAX_FRAGMENT_COUNT)
    val allowedMask = (1 shl fragmentCount) - 1
    require(missingMask in 1..allowedMask) { "Missing-fragment mask is outside the transfer" }
    return (0 until fragmentCount).filter { missingMask and (1 shl it) != 0 }
}

/** Returns a bitmask of fragments not yet persisted by the receiver. */
internal fun imageMissingFragmentMask(fragmentCount: Int, receivedIndices: List<Int>): Int {
    require(fragmentCount in 1..ImageTransferProtocol.MAX_FRAGMENT_COUNT)
    require(receivedIndices.all { it in 0 until fragmentCount })
    val receivedMask = receivedIndices.distinct().fold(0) { mask, index -> mask or (1 shl index) }
    return ((1 shl fragmentCount) - 1) and receivedMask.inv()
}

/** Resolves the local node number only for the exact radio session identity. */
internal fun localNodeNumForImageSessionIdentity(
    session: RadioSessionContext,
    identity: ConnectionIdentity?,
): Int? = identity
    ?.takeIf { it.address == session.address && it.sessionGeneration == session.generation }
    ?.nodeNum

/** Only explicit negative radio receipts make a recovery fragment safe to retry in this round. */
internal fun isImageRecoveryFragmentRetryable(receipt: QueueReceipt): Boolean =
    receipt == QueueReceipt.Rejected || receipt == QueueReceipt.NotDispatched

/** Only explicit negative radio receipts make an incoming recovery request safe to retry in this round. */
internal fun isImageRecoveryRequestRetryable(receipt: QueueReceipt): Boolean =
    receipt == QueueReceipt.Rejected || receipt == QueueReceipt.NotDispatched
