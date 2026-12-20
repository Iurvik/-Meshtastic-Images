# Image Transfer Protocol v1

Status: approved
Branch: `image-prototype`
Port: `PRIVATE_APP` (256)

## 1. Scope and transport

This protocol transfers encoded images between compatible modified Meshtastic applications. It uses ordinary mesh packets; no firmware change is required. Packets are broadcast to the mesh. Stock applications do not understand this private payload, and their behavior for unknown `PRIVATE_APP` data is not guaranteed.

Image packets use `want_ack=false`. Delivery is tracked by this protocol's recovery mechanism, not by ordinary message ACKs. The transport is codec-agnostic.

The serialized protobuf `Data` envelope must pass `Data.ADAPTER.isWithinSizeLimit(...)` before sending. The SDK's `DATA_PAYLOAD_LEN=233` is a limit for the serialized Data envelope, not a guarantee that 233 raw application bytes fit. Implementations must validate the complete serialized envelope.

## 2. Packet encoding

All multi-byte integers are unsigned and Big Endian. Unknown versions/types are ignored.

### 2.1 IMAGE_FRAGMENT (type 1)

| Field | Size | Meaning |
|---|---:|---|
| magic | 2 | ASCII `MI`, bytes `0x4D 0x49` |
| version | 1 | `1` |
| type | 1 | `1` = IMAGE_FRAGMENT |
| imageId | 4 | Non-zero uint32, unique per sender for at least 24 hours |
| fragmentIndex | 1 | Zero-based index |
| fragmentCount | 1 | Total fragments, 1–16 |
| encodedSize | 2 | Total codec byte count after reassembly |
| imageCrc32 | 4 | CRC32 of complete encoded image |
| fragmentCrc16 | 2 | CRC16 of fragmentData only |
| fragmentData | variable | Codec bytes for this fragment |

Header size is 18 bytes. The codec fragment is at most 192 bytes **including** its existing 3-byte codec wrapper, so the complete outer packet is at most 210 bytes. The embedded codec fragment index must equal the outer `fragmentIndex`. Require `0 <= fragmentIndex < fragmentCount <= 16`.

Transfer identity is the sender node ID from `MeshPacket.from` plus `imageId`; sender ID is not repeated in the payload.

CRC16 is CRC-16/CCITT-FALSE over `fragmentData`: polynomial `0x1021`, init `0xFFFF`, refin/refout false, xorout `0x0000`.

CRC32 is CRC-32/ISO-HDLC over the entire reconstructed encoded image, concatenated in fragment-index order: reflected polynomial `0xEDB88320`, init `0xFFFFFFFF`, refin/refout true, xorout `0xFFFFFFFF`.

Publish an image only when every fragment is present, reconstructed size equals `encodedSize`, and CRC32 matches.

### 2.2 RECOVERY_REQUEST (type 2)

Fixed length: 20 bytes.

| Field | Size | Meaning |
|---|---:|---|
| magic | 2 | `MI` |
| version | 1 | `1` |
| type | 1 | `2` = RECOVERY_REQUEST |
| imageId | 4 | Transfer image ID |
| targetSenderNode | 4 | Node ID of original sender |
| imageCrc32 | 4 | Expected complete-image CRC32 |
| fragmentCount | 1 | Original fragment count |
| round | 1 | Recovery round, 1–3 |
| missingMask | 2 | Bit 0 represents fragment 0 |

Recovery requests are broadcast. Only `targetSenderNode` processes a request. Bits at positions greater than or equal to `fragmentCount` must be zero; a zero mask is invalid.

There are no separate ACK, NAK, or COMPLETE packet types. Re-sending original type-1 fragments is the recovery response.

## 3. Reassembly, validation, and deduplication

Receivers accept fragments in any order and persist valid fragments. A bad fragment CRC16 is discarded and remains missing.

Deduplicate by sender node + imageId + fragment index. An identical duplicate is ignored. Different bytes for the same fragment, or inconsistent transfer metadata (fragment count, encoded size, image CRC), is a transfer conflict; do not silently overwrite existing data.

A receiver may complete and publish only after all validation in section 2.1 succeeds. A receiver that heard zero fragments cannot know a transfer exists and therefore cannot request recovery.

## 4. Recovery procedure

1. After 60 seconds without a new valid fragment, an incomplete receiver prepares a recovery request.
2. Wait a random 5–15 seconds before dispatching the request.
3. During that delay, listen for requests for the same sender/imageId/CRC/round. If another request's mask covers all locally missing fragments, suppress the local request. If it covers only some, remove those bits and request the remainder.
4. Wait for retransmitted fragments. If still incomplete, proceed to the next round.
5. Maximum: 3 recovery rounds. Retain incomplete transfers for up to 24 hours, then clean them up.

Recovery requests can be lost; delivery is best-effort and is not guaranteed.

## 5. Sender recovery state

The sender persists the original encoded image and fragments for up to 24 hours. Accept a recovery request only when target node, imageId, image CRC, fragment count, and round match a retained outgoing transfer.

Union valid requested masks per transfer and round. Deduplicate repeated requests from the same receiver in that round. Retransmit each requested original fragment no more than once per round, preserving identical bytes and metadata. Expire outgoing recovery state after 24 hours.

## 6. Scheduling and lifecycle

- Use one image-send worker; do not run parallel image workers.
- The first fragment of the first initial transfer may dispatch immediately.
- Apply a random 5–15 second pacing delay between subsequent image packet dispatches, including initial and recovery packets.
- Start the next new image no earlier than 10 minutes after dispatch of the final initial fragment of the previous image.
- Recovery retransmissions do not reset or extend the 10-minute initial-transfer timer.
- Measure the 10-minute interval from initial-fragment dispatch, not from ACK/NAK, queue receipt, or retransmission completion.
- Disconnect stops the worker. Reconnect resumes persisted work from Room.
- An uncertain dispatch/queue receipt must not trigger immediate retransmission: the packet may already be in the radio queue. Reconcile after reconnect or through recovery.
- SDK admission, dispatch, and queue receipts are not proof that every mesh recipient received the image.
- The 5–15 second interval is application pacing between dispatch submissions. SDK backpressure may make actual over-the-air spacing longer.

Use the SDK paced-send API. Observe queue receipts independently so waiting for a receipt does not block scheduling. A queue receipt of `Accepted` confirms local radio admission only; `Unconfirmed` does not prove the packet was not sent. Ordinary `MessageHandle.await()` is not the delivery mechanism for broadcast image completion.

## 7. Persistence and retention

Persist outgoing transfer data and incomplete incoming transfer state for up to 24 hours. On reconnect, resume from persisted state without blindly resending packets whose dispatch outcome is uncertain. Expire and clean up transfer state after the retention window.

## 8. Protocol v1 constants

| Constant | Value |
|---|---:|
| Version | 1 |
| Port | PRIVATE_APP (256) |
| IMAGE_FRAGMENT type | 1 |
| RECOVERY_REQUEST type | 2 |
| Maximum fragments | 16 |
| Maximum codec fragment | 192 bytes (includes 3-byte codec wrapper) |
| Outer fragment header | 18 bytes |
| Maximum outer fragment packet | 210 bytes |
| Recovery request | 20 bytes |
| Inactivity before recovery | 60 seconds |
| Random pacing/backoff | 5–15 seconds |
| Maximum recovery rounds | 3 |
| Minimum gap before next initial image | 10 minutes after previous final initial-fragment dispatch |
| Transfer retention | 24 hours |
| `want_ack` | false |

Any incompatible wire-format change requires a new protocol version.
