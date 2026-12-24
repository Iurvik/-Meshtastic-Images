/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.core.database

import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import org.meshtastic.core.database.entity.ContactSettings
import org.meshtastic.core.database.entity.DiscoveredNodeEntity
import org.meshtastic.core.database.entity.DiscoveryPresetResultEntity
import org.meshtastic.core.database.entity.DiscoverySessionEntity
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.database.entity.MeshLog
import org.meshtastic.core.database.entity.MetadataEntity
import org.meshtastic.core.database.entity.MyNodeEntity
import org.meshtastic.core.database.entity.NodeEntity
import org.meshtastic.core.database.entity.Packet
import org.meshtastic.core.database.entity.ReactionEntity
import org.meshtastic.core.database.entity.SignalSampleEntity
import org.meshtastic.core.database.entity.SignalSurveySessionEntity
import org.meshtastic.core.database.entity.TracerouteNodePositionEntity
import org.meshtastic.core.model.DataPacket
import org.meshtastic.core.model.NodeAddress
import org.meshtastic.proto.DeviceMetadata
import org.meshtastic.proto.HardwareModel
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Position
import org.meshtastic.proto.User
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies [DatabaseMerger] folds a secondary transport's DB into the canonical one for the same node: message history
 * combines with fresh non-colliding ids and stays searchable, node notes are preserved without clobbering, and
 * reactions dedupe on their composite key. This is the data-integrity path for cross-transport DB unification.
 */
class DatabaseMergerTest {

    // Same physical node reached over two transports → same myNodeNum in both DBs.
    private val nodeNum = 0x1234

    // The source DB's file name — the key under which a completed merge is recorded in `dest`.
    private val sourceName = "meshtastic_database_source"

    private val source: MeshtasticDatabase = getInMemoryDatabaseBuilder().build()
    private val dest: MeshtasticDatabase = getInMemoryDatabaseBuilder().build()

    @AfterTest
    fun tearDown() {
        source.close()
        dest.close()
    }

    private fun myNode() = MyNodeEntity(
        myNodeNum = nodeNum,
        model = "TBEAM",
        firmwareVersion = "2.5.0",
        minAppVersion = 1,
        hasWifi = false,
    )

    private fun textPacket(contact: String, text: String, time: Long) = Packet(
        uuid = 0L, // auto-generated
        myNodeNum = nodeNum,
        port_num = PortNum.TEXT_MESSAGE_APP.value,
        contact_key = contact,
        received_time = time,
        read = true,
        data =
        DataPacket(
            to = NodeAddress.ID_BROADCAST,
            bytes = text.encodeToByteArray().toByteString(),
            dataType = PortNum.TEXT_MESSAGE_APP.value,
        ),
        messageText = text, // FTS indexes this column
    )

    private fun node(num: Int, notes: String = "", displayName: String = "") = NodeEntity(
        num = num,
        user =
        User.Builder()
            .also { wb ->
                wb.id = "!$num"
                wb.long_name = "Node $num"
                wb.hw_model = HardwareModel.TBEAM
            }
            .build(),
        notes = notes,
        displayName = displayName,
    )

    private fun logEntry(uuid: String, portNum: Int, time: Long) = MeshLog(
        uuid = uuid,
        message_type = "Packet",
        received_date = time,
        raw_message = "",
        fromNum = 30,
        portNum = portNum,
    )

    @Test
    fun mergeFoldsSecondaryTransportIntoCanonical() = runTest {
        // Canonical (dest): one message, a noted node (#10), an un-noted node (#20), a contact setting, a reaction.
        dest.nodeInfoDao().setMyNodeInfo(myNode())
        dest.packetDao().insert(textPacket("0!broadcast", "destmsg", time = 100))
        dest.nodeInfoDao().upsert(node(10, notes = "keep me"))
        dest.nodeInfoDao().upsert(node(20)) // no notes yet
        dest.nodeInfoDao().upsert(node(50, displayName = "dest name"))
        dest.nodeInfoDao().upsert(node(60))
        dest.packetDao().upsertContactSettings(listOf(ContactSettings(contact_key = "0!broadcast", muteUntil = 999)))
        dest
            .packetDao()
            .insert(ReactionEntity(myNodeNum = nodeNum, replyId = 1, userId = "!u", emoji = "👍", timestamp = 1))
        dest.meshLogDao().insert(logEntry("destlog", PortNum.TELEMETRY_APP.value, time = 50))
        dest
            .nodeInfoDao()
            .upsert(
                MetadataEntity(num = 10, proto = DeviceMetadata.Builder().build(), timestamp = 1000),
            ) // newer than src

        // Secondary (source): two messages, notes for #20 (dest blank → fill) and a source-only node (#30 → insert),
        // the same reaction (dedupe) plus a new one, and a conflicting contact setting (dest's must win).
        source.nodeInfoDao().setMyNodeInfo(myNode())
        source.packetDao().insert(textPacket("0!broadcast", "srcmsgone", time = 200))
        source.packetDao().insert(textPacket("0!broadcast", "srcmsgtwo", time = 300))
        source.nodeInfoDao().upsert(node(20, notes = "src note"))
        source.nodeInfoDao().upsert(node(30, notes = "src-only note"))
        source.nodeInfoDao().upsert(node(50, displayName = "src name"))
        source.nodeInfoDao().upsert(node(60, displayName = "src name"))
        source.packetDao().upsertContactSettings(listOf(ContactSettings(contact_key = "0!broadcast", muteUntil = 1)))
        source
            .packetDao()
            .insert(ReactionEntity(myNodeNum = nodeNum, replyId = 1, userId = "!u", emoji = "👍", timestamp = 1))
        source
            .packetDao()
            .insert(ReactionEntity(myNodeNum = nodeNum, replyId = 1, userId = "!v", emoji = "❤️", timestamp = 2))
        // Telemetry + position history (audit log) plus a traceroute position referencing a log entry.
        source.meshLogDao().insert(logEntry("srctelemetry", PortNum.TELEMETRY_APP.value, time = 200))
        source.meshLogDao().insert(logEntry("srcposition", PortNum.POSITION_APP.value, time = 210))
        source
            .tracerouteNodePositionDao()
            .insertAll(
                listOf(
                    TracerouteNodePositionEntity(
                        logUuid = "srcposition",
                        requestId = 7,
                        nodeNum = 30,
                        position = Position.Builder().build(),
                    ),
                ),
            )
        source.nodeInfoDao().upsert(node(40)) // source-only node, no notes → still brought over
        source
            .nodeInfoDao()
            .upsert(
                MetadataEntity(num = 10, proto = DeviceMetadata.Builder().build(), timestamp = 500),
            ) // older → dest wins
        source
            .nodeInfoDao()
            .upsert(
                MetadataEntity(num = 30, proto = DeviceMetadata.Builder().build(), timestamp = 500),
            ) // dest lacks → added
        val srcSession =
            source
                .discoveryDao()
                .insertSession(
                    DiscoverySessionEntity(timestamp = 1, presetsScanned = "LongFast", homePreset = "LongFast"),
                )
        val srcPreset =
            source
                .discoveryDao()
                .insertPresetResult(DiscoveryPresetResultEntity(sessionId = srcSession, presetName = "LongFast"))
        source
            .discoveryDao()
            .insertDiscoveredNodes(listOf(DiscoveredNodeEntity(presetResultId = srcPreset, nodeNum = 30L)))
        // Both sides hold a survey session with the same id, so the source's is re-keyed and its reading follows it.
        val srcSurvey =
            source.signalSampleDao().insertSession(SignalSurveySessionEntity(startedAt = 5, modemPreset = "LONG_FAST"))
        val dstSurvey = dest.signalSampleDao().insertSession(SignalSurveySessionEntity(startedAt = 6))
        val reading =
            SignalSampleEntity(
                sessionId = srcSurvey,
                time = 5,
                latitude = 1.0,
                longitude = 2.0,
                fromNum = 30,
                rssi = -90,
                direct = true,
            )
        source.signalSampleDao().insert(reading)
        dest.signalSampleDao().insert(reading.copy(sessionId = dstSurvey, time = 6, rssi = -100))

        DatabaseMerger.merge(source, dest, sourceName)

        // Survey sessions from both transports are kept, each still holding its own reading.
        val surveys = dest.signalSampleDao().getAllSessions().sortedBy { it.startedAt }
        assertEquals(listOf<String?>("LONG_FAST", null), surveys.map { it.modemPreset })
        assertEquals(2, surveys.map { it.id }.toSet().size)
        assertEquals(listOf(-90), dest.signalSampleDao().getSamples(surveys[0].id).map { it.rssi })
        assertEquals(listOf(-100), dest.signalSampleDao().getSamples(surveys[1].id).map { it.rssi })

        // Packets: 1 + 2, with fresh distinct non-zero uuids (no collision with dest's existing uuid).
        val packets = dest.packetDao().getAllPacketsSnapshot()
        assertEquals(3, packets.size, "all messages combined")
        assertEquals(3, packets.map { it.uuid }.toSet().size, "uuids are unique")
        assertTrue(packets.none { it.uuid == 0L }, "every merged packet got a real id")

        // Merged messages remain searchable via the rebuilt FTS index.
        assertEquals(1, dest.packetDao().searchMessages("srcmsgone").size, "copied message is searchable")

        // Node notes: dest's existing note kept, blank note filled from source, source-only node brought over.
        assertEquals("keep me", dest.nodeInfoDao().getNodeByNum(10)?.node?.notes)
        assertEquals("src note", dest.nodeInfoDao().getNodeByNum(20)?.node?.notes)
        assertNotNull(dest.nodeInfoDao().getNodeByNum(30), "source-only noted node inserted")

        // Display names follow the same rule: dest's kept, blank filled from source.
        assertEquals("dest name", dest.nodeInfoDao().getNodeByNum(50)?.node?.displayName)
        assertEquals("src name", dest.nodeInfoDao().getNodeByNum(60)?.node?.displayName)

        // Reactions dedupe on composite PK: R1 (already in dest) + R2 (new) = 2.
        assertEquals(2, dest.packetDao().getAllReactionsSnapshot().size)

        // Contact settings: destination's value wins on conflict (IGNORE), never overwritten.
        assertEquals(
            999,
            dest.packetDao().getAllContactSettingsSnapshot().first { it.contact_key == "0!broadcast" }.muteUntil,
        )

        // Telemetry/position history lives in the audit log: both transports' entries combine, and traceroute
        // positions come along with their (now-present) parent log rows.
        assertEquals(3, dest.meshLogDao().getAllLogsSnapshot().size, "log history from both transports combined")
        assertEquals(1, dest.tracerouteNodePositionDao().getAllSnapshot().size, "traceroute positions merged")

        // Source-only nodes are brought over even without notes.
        assertNotNull(dest.nodeInfoDao().getNodeByNum(40), "source-only node brought over")

        // Metadata: newest timestamp wins on overlap, source-only rows added.
        val metadata = dest.nodeInfoDao().getAllMetadataSnapshot().associateBy { it.num }
        assertEquals(1000, metadata[10]?.timestamp, "dest's newer metadata kept")
        assertNotNull(metadata[30], "source-only metadata inserted")

        // Discovery: the session → preset → node chain is appended with rewired foreign keys.
        val sessions = dest.discoveryDao().getAllSessionsSnapshot()
        assertEquals(1, sessions.size, "discovery session appended")
        val presets = dest.discoveryDao().getPresetResults(sessions.first().id)
        assertEquals(1, presets.size, "preset appended under rewired session id")
        assertEquals(
            1,
            dest.discoveryDao().getDiscoveredNodes(presets.first().id).size,
            "node appended under rewired preset id",
        )
    }

    @Test
    fun mergePreservesCompletedImagesAndCombinesTransferFragments() = runTest {
        dest.imageMessageDao().insert(
            ImageMessageEntity(
                imageId = 7,
                contactKey = "0!node",
                fromNum = 10,
                toNum = nodeNum,
                receivedTime = 100,
                isOutgoing = false,
                imageData = byteArrayOf(1, 2, 3),
            ),
        )
        source.imageMessageDao().insert(
            ImageMessageEntity(
                imageId = 7,
                contactKey = "0!node",
                fromNum = 10,
                toNum = nodeNum,
                receivedTime = 100,
                isOutgoing = false,
                imageData = byteArrayOf(1, 2, 3),
            ),
        )
        source.imageMessageDao().insert(
            ImageMessageEntity(
                imageId = 8,
                contactKey = "0!node",
                fromNum = 11,
                toNum = nodeNum,
                receivedTime = 200,
                isOutgoing = true,
                imageData = byteArrayOf(4, 5, 6),
            ),
        )

        dest.imageTransferDao().saveTransferWithFragment(
            ImageTransferEntity(
                senderNode = 10L,
                imageId = 42L,
                fragmentCount = 3,
                encodedSize = 6,
                imageCrc32 = 1234L,
                isOutgoing = false,
                contactKey = "0!node",
                createdAt = 10,
                updatedAt = 20,
                lastFragmentAt = 20,
                lastInitialDispatchAt = 15,
                recoveryRound = 1,
                requestedMask = 0b001,
            ),
            ImageTransferFragmentEntity(
                senderNode = 10L,
                imageId = 42L,
                fragmentIndex = 0,
                fragmentData = byteArrayOf(1, 2),
                status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                updatedAt = 20,
            ),
        )
        source.imageTransferDao().saveTransferWithFragment(
            ImageTransferEntity(
                senderNode = 10L,
                imageId = 42L,
                fragmentCount = 3,
                encodedSize = 6,
                imageCrc32 = 1234L,
                isOutgoing = false,
                contactKey = "0!node",
                createdAt = 5,
                updatedAt = 30,
                lastFragmentAt = 30,
                lastInitialDispatchAt = 25,
                recoveryRound = 2,
                requestedMask = 0b100,
            ),
            ImageTransferFragmentEntity(
                senderNode = 10L,
                imageId = 42L,
                fragmentIndex = 0,
                fragmentData = byteArrayOf(1, 2),
                status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                updatedAt = 30,
            ),
        )
        source.imageTransferDao().insertFragmentsIgnore(
            listOf(
                ImageTransferFragmentEntity(
                    senderNode = 10L,
                    imageId = 42L,
                    fragmentIndex = 1,
                    fragmentData = byteArrayOf(3, 4),
                    status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                    updatedAt = 30,
                ),
            ),
        )

        DatabaseMerger.merge(source, dest, sourceName)

        val images = dest.imageMessageDao().getAllSnapshot()
        assertEquals(2, images.size, "duplicate completed image is not inserted twice")
        assertTrue(images.any { it.imageId == 8 && it.imageData.contentEquals(byteArrayOf(4, 5, 6)) })

        val transfer = dest.imageTransferDao().getTransfer(10L, 42L)
        assertNotNull(transfer)
        assertEquals(30L, transfer.lastFragmentAt)
        assertEquals(25L, transfer.lastInitialDispatchAt)
        assertEquals(2, transfer.recoveryRound)
        assertEquals(0b100, transfer.requestedMask)
        assertEquals(2, dest.imageTransferDao().getFragments(10L, 42L).size)
    }

    @Test
    fun mergeNeverReopensCompletedImageTransfers() = runTest {
        // A newer in-progress snapshot from a secondary transport must not reopen a completed transfer.
        dest.imageTransferDao().insertTransfer(
            ImageTransferEntity(
                senderNode = 30L,
                imageId = 100L,
                fragmentCount = 1,
                encodedSize = 2,
                imageCrc32 = 123L,
                isOutgoing = true,
                contactKey = "0!node",
                createdAt = 1,
                updatedAt = 10,
                lastFragmentAt = 10,
                state = ImageTransferEntity.STATE_COMPLETE,
            ),
        )
        source.imageTransferDao().insertTransfer(
            ImageTransferEntity(
                senderNode = 30L,
                imageId = 100L,
                fragmentCount = 1,
                encodedSize = 2,
                imageCrc32 = 123L,
                isOutgoing = true,
                contactKey = "0!node",
                createdAt = 1,
                updatedAt = 30,
                lastFragmentAt = 30,
                state = ImageTransferEntity.STATE_IN_PROGRESS,
            ),
        )

        // The reverse ordering must also preserve completion.
        dest.imageTransferDao().insertTransfer(
            ImageTransferEntity(
                senderNode = 30L,
                imageId = 101L,
                fragmentCount = 1,
                encodedSize = 2,
                imageCrc32 = 456L,
                isOutgoing = true,
                contactKey = "0!node",
                createdAt = 1,
                updatedAt = 30,
                lastFragmentAt = 30,
                state = ImageTransferEntity.STATE_IN_PROGRESS,
            ),
        )
        source.imageTransferDao().insertTransfer(
            ImageTransferEntity(
                senderNode = 30L,
                imageId = 101L,
                fragmentCount = 1,
                encodedSize = 2,
                imageCrc32 = 456L,
                isOutgoing = true,
                contactKey = "0!node",
                createdAt = 1,
                updatedAt = 10,
                lastFragmentAt = 10,
                state = ImageTransferEntity.STATE_COMPLETE,
            ),
        )

        DatabaseMerger.merge(source, dest, sourceName)

        assertEquals(
            ImageTransferEntity.STATE_COMPLETE,
            dest.imageTransferDao().getTransfer(30L, 100L)?.state,
            "newer in-progress snapshot cannot reopen a completed transfer",
        )
        assertEquals(
            ImageTransferEntity.STATE_COMPLETE,
            dest.imageTransferDao().getTransfer(30L, 101L)?.state,
            "older completed snapshot still wins over in-progress",
        )
    }

    @Test
    fun mergeNeverReopensExpiredImageTransfers() = runTest {
        dest.imageTransferDao().insertTransfer(
            ImageTransferEntity(
                senderNode = 31L,
                imageId = 102L,
                fragmentCount = 1,
                encodedSize = 2,
                imageCrc32 = 789L,
                isOutgoing = false,
                contactKey = "0!node",
                createdAt = 1,
                updatedAt = 10,
                lastFragmentAt = 10,
                state = ImageTransferEntity.STATE_EXPIRED,
            ),
        )
        source.imageTransferDao().insertTransfer(
            ImageTransferEntity(
                senderNode = 31L,
                imageId = 102L,
                fragmentCount = 1,
                encodedSize = 2,
                imageCrc32 = 789L,
                isOutgoing = false,
                contactKey = "0!node",
                createdAt = 1,
                updatedAt = 30,
                lastFragmentAt = 30,
                state = ImageTransferEntity.STATE_IN_PROGRESS,
            ),
        )

        DatabaseMerger.merge(source, dest, sourceName)

        assertEquals(
            ImageTransferEntity.STATE_EXPIRED,
            dest.imageTransferDao().getTransfer(31L, 102L)?.state,
            "a newer stale in-progress snapshot cannot reopen an expired transfer",
        )
    }

    @Test
    fun mergeMarksConflictingImageTransferWithoutReplacingFragmentBytes() = runTest {
        dest.imageTransferDao().saveTransferWithFragment(
            ImageTransferEntity(
                senderNode = 20L,
                imageId = 99L,
                fragmentCount = 2,
                encodedSize = 4,
                imageCrc32 = 4321L,
                isOutgoing = false,
                contactKey = "0!node",
                createdAt = 10,
                updatedAt = 20,
                lastFragmentAt = 20,
            ),
            ImageTransferFragmentEntity(
                senderNode = 20L,
                imageId = 99L,
                fragmentIndex = 0,
                fragmentData = byteArrayOf(1, 2),
                status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                updatedAt = 20,
            ),
        )
        source.imageTransferDao().saveTransferWithFragment(
            ImageTransferEntity(
                senderNode = 20L,
                imageId = 99L,
                fragmentCount = 2,
                encodedSize = 4,
                imageCrc32 = 4321L,
                isOutgoing = false,
                contactKey = "0!node",
                createdAt = 10,
                updatedAt = 30,
                lastFragmentAt = 30,
            ),
            ImageTransferFragmentEntity(
                senderNode = 20L,
                imageId = 99L,
                fragmentIndex = 0,
                fragmentData = byteArrayOf(9, 9),
                status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                updatedAt = 30,
            ),
        )

        DatabaseMerger.merge(source, dest, sourceName)

        val transfer = dest.imageTransferDao().getTransfer(20L, 99L)
        assertNotNull(transfer)
        assertEquals(ImageTransferEntity.STATE_CONFLICT, transfer.state)
        val fragment = dest.imageTransferDao().getFragment(20L, 99L, 0)
        assertNotNull(fragment)
        assertTrue(fragment.fragmentData.contentEquals(byteArrayOf(1, 2)), "destination bytes are never overwritten")
    }

    @Test
    fun staleAssociationAtCommitRollsBackEntireMerge() = runTest {
        source.nodeInfoDao().setMyNodeInfo(myNode())
        source.packetDao().insert(textPacket("0!broadcast", "must-not-commit", time = 200))

        var authorityChecks = 0
        assertFailsWith<StaleAssociationException> {
            DatabaseMerger.merge(
                source = source,
                dest = dest,
                sourceName = sourceName,
                isAssociationActive = { authorityChecks++ == 0 },
            )
        }

        assertEquals(2, authorityChecks, "authority is revalidated immediately before commit")
        assertTrue(dest.packetDao().getAllPacketsSnapshot().isEmpty(), "stale merge writes must roll back")
        assertTrue(!dest.mergeMarkerDao().isMerged(sourceName), "stale merge marker must roll back")
    }

    @Test
    fun alreadyMergedPathRechecksAssociationAuthority() = runTest {
        DatabaseMerger.merge(source, dest, sourceName)
        var authorityChecks = 0

        assertFailsWith<StaleAssociationException> {
            DatabaseMerger.merge(
                source = source,
                dest = dest,
                sourceName = sourceName,
                isAssociationActive = { authorityChecks++ == 0 },
            )
        }

        assertEquals(2, authorityChecks, "already-merged path must revalidate authority before returning")
    }

    /**
     * Regression for #6230: a crash after the merge transaction commits but before the address alias is persisted
     * re-runs [DatabaseMerger.merge] on the next connection. The non-idempotent tables (packets, discovery) must not be
     * duplicated. The durable per-source merge marker, written inside the merge transaction, makes the second merge a
     * no-op.
     */
    @Test
    fun mergeIsIdempotentAcrossRetry() = runTest {
        source.nodeInfoDao().setMyNodeInfo(myNode())
        source.packetDao().insert(textPacket("0!broadcast", "srcmsgone", time = 200))
        source.packetDao().insert(textPacket("0!broadcast", "srcmsgtwo", time = 300))
        val srcSession =
            source
                .discoveryDao()
                .insertSession(
                    DiscoverySessionEntity(timestamp = 1, presetsScanned = "LongFast", homePreset = "LongFast"),
                )
        val srcPreset =
            source
                .discoveryDao()
                .insertPresetResult(DiscoveryPresetResultEntity(sessionId = srcSession, presetName = "LongFast"))
        source
            .discoveryDao()
            .insertDiscoveredNodes(listOf(DiscoveredNodeEntity(presetResultId = srcPreset, nodeNum = 30L)))

        DatabaseMerger.merge(source, dest, sourceName)

        val packetsAfterFirst = dest.packetDao().getAllPacketsSnapshot().size
        val sessionsAfterFirst = dest.discoveryDao().getAllSessionsSnapshot().size
        assertEquals(2, packetsAfterFirst, "both source packets merged once")
        assertEquals(1, sessionsAfterFirst, "source discovery session merged once")

        // Simulate the crash-window retry: same source folded into the same dest again.
        DatabaseMerger.merge(source, dest, sourceName)

        assertEquals(
            packetsAfterFirst,
            dest.packetDao().getAllPacketsSnapshot().size,
            "packets not duplicated on retry",
        )
        assertEquals(
            sessionsAfterFirst,
            dest.discoveryDao().getAllSessionsSnapshot().size,
            "discovery sessions not duplicated on retry",
        )
    }
}
