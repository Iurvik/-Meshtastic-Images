# Dither24 image codec audit

Status: source recovered and audited; this document records the observed reference format. It is **not yet a declaration that the codec is production-ready**. A versioned, executable specification and golden test vectors are still required before the Android encoder/decoder is integrated.

Reference source: personal Library file `dither24.html` (uploaded 2026-12-19). The file contains a browser-side encoder, decoder, and loss simulator for two image modes.

## 1. Relationship to IMAGE_TRANSFER_PROTOCOL_V1

The outer transport remains unchanged:

- `IMAGE_FRAGMENT` carries one complete codec packet in `fragmentData`.
- `fragmentCount` is the codec packet count `P`.
- Outer `fragmentIndex` must equal the codec packet index.
- All fragments for one transfer are grouped by sender node + `imageId`.
- Outer CRC16 validates each fragment; outer CRC32 validates the concatenated codec packets in index order.
- Maximum codec packet size is 192 bytes, including its 3-byte codec header.
- The current outer protocol version 1 is the only version discriminator in the recovered reference. There is no independent codec-version field in the 3-byte header.

The reference UI chooses P from 5 through 12 (default 9). The outer transport allows up to 16. Until higher values have test vectors, the Dither24 profile should retain the reference range 5..12.

## 2. Common 3-byte codec packet header

The JavaScript `mkPk(mode, v, idx, P, extra, param, payload)` constructs:

| Byte | Bits | Meaning |
|---|---|---|
| 0 | 7..5 | mode: 0 = raster, 1 = vector; 2..7 reserved |
| 0 | 4 | orientation: 0 = landscape, 1 = portrait |
| 0 | 3..0 | zero-based packet index |
| 1 | 7..4 | total packet count P |
| 1 | 3..0 | extra; reference encoder writes 0 |
| 2 | 7..0 | mode-specific parameter |

All packets in a transfer must have identical mode, orientation, P, extra, and parameter. Packet indexes must be unique and in `0 until P`. The outer fragment index/count must match these values exactly.

The browser decoder takes common metadata from the first available packet and does not strictly validate every other packet. A production decoder MUST validate every received packet before decoding and reject inconsistent metadata, duplicate indexes with different bytes, reserved modes, unsupported extra values, and out-of-range fields.

## 3. Mode 0 — raster

### Header parameter and dimensions

Byte 2 is a quality index `q` in 0..32.

- `a = 32 + 4*q`
- `short = 4 * round(a * 0.75 / 4)`
- Landscape: `width = a`, `height = short`
- Portrait: `width = short`, `height = a`

Thus the reference range is 32×24 through 160×120 (swapped for portrait). The encoder searches for the highest q whose packets all fit.

### Pixel and color planes

- Luma is quantized to 4 bits: `round(Y / 17)`, clamped to 0..15.
- Chroma is sampled per 4×4 pixel block.
- Cb and Cr are each quantized to 15 symbols (0..14); symbol 7 is neutral.
- Each packet contains a 6-bit count of its assigned block rows, then each row index in 6 bits, then the luma plane for four pixel rows and the Cb/Cr block rows.
- Each packet is independently arithmetic-coded. Predictor is MED; residuals are modular; adaptive probability contexts are used for the luma plane. The 15-symbol chroma planes use one context.

### Distribution and loss behavior

Rows are assigned by estimated encoded cost to balance packet sizes; adjacent rows are avoided where possible. This is a weighted assignment, not a strict `row % P == packetIndex` mapping despite the explanatory comment in the HTML.

The browser decoder leaves missing rows at initialized values and reports the number of missing rows. It does not reconstruct exact lost data. The reference renderer may still display a partial image.

The raster compressed body is limited to 189 bytes, so header + body is at most 192 bytes.

## 4. Mode 1 — vector + color

### Header parameter

Byte 2 packs two indexes:

- high bits: index into grid sizes [64, 80, 96, 128, 160, 192];
- low two bits: index into cell sizes [4, 8, 16].

The selected grid is 4:3, swapped for portrait. Cell size must divide both grid dimensions. Values outside these lists or invalid combinations are rejected.

### Per-packet body

Immediately after the common 3-byte header, every packet repeats four one-byte grayscale fill values (four tone levels). These are followed by an independently arithmetic-coded body:

1. contour count;
2. for each contour: 2-bit tone layer, point count, absolute first coordinate, then zig-zag encoded coordinate deltas;
3. 6-bit count of assigned chroma rows;
4. each chroma row index in 6 bits;
5. Cb and Cr planes for each assigned row.

The three contour layers come from three image thresholds; the four fill values represent the four base tones. The decoder rebuilds closed, smoothed vector paths and colorizes using the decoded chroma planes.

Contours are distributed between packets by a greedy load estimate. Chroma rows are assigned by weighted balancing, with adjacent rows avoided where possible. Missing packet data produces missing contours/chroma rows; the reference decoder does not synthesize the missing geometry.

The compressed vector body is limited to 185 bytes. Together with the 3-byte common header and four fill bytes, a packet is at most 192 bytes.

## 5. Shared entropy coding

The source implements a binary adaptive arithmetic coder (classes `AE` and `AD`) with:

- 32-entry probability models initialized to 1024;
- 11-bit probability split;
- adaptation shift of 5;
- byte normalization below range 0x01000000;
- a separate equiprobable raw-bit path;
- a custom finalization that trims trailing zero bytes;
- decoder zero-padding when the input stream is exhausted.

Unsigned residual values use a unary prefix plus a binary suffix with adaptive models. Signed deltas use zig-zag mapping. Plane prediction uses the median edge detector (MED).

A Kotlin port must preserve byte-for-byte behavior, integer overflow semantics, bit order, model reset boundaries, and finalization. It must not rely on a generic arithmetic-coding library unless byte-for-byte compatibility is demonstrated.

## 6. Gaps found in the reference HTML

1. No explicit codec version exists inside the codec header; compatibility is currently tied to outer protocol version 1.
2. The browser decoder does not validate common metadata across packets.
3. The browser decoder is permissive: arithmetic decoder reads past the end as zero, and there are no comprehensive malformed-stream or resource-bound checks.
4. The HTML does not contain committed golden byte fixtures for both modes.
5. No cross-language conformance tests exist.
6. Loss simulation demonstrates partial rendering, not exact recovery; exact recovery remains the responsibility of the outer fragment/recovery protocol.
7. The row-distribution comment is more specific than the actual weighted assignment algorithm.
8. Encoder preprocessing uses browser canvas and UI parameters (gamma, saturation, vector threshold/contour tolerance and working resolution). These are sender-side choices; the receiver only needs the on-wire decode parameters.

## 7. Implementation status — strict packet envelope

Implemented in `core/repository/.../images/Dither24Codec.kt`:

- parses the three-byte Dither24 header;
- validates supported modes, orientation, packet count (reference profile 5..12), index, reserved `extra`, and mode-specific parameters;
- validates raster dimensions/quality and vector grid/cell combinations;
- validates a complete packet set in arbitrary arrival order and rejects missing/duplicate indexes or transfer-wide metadata mismatches.

Tests are in `feature/messaging/.../images/Dither24CodecTest.kt` and cover raster/vector, portrait/landscape, out-of-order packets, incomplete sets, duplicates, and malformed/inconsistent headers. These tests validate framing only; they do **not** claim to decode the entropy-coded body.

## 8. Required work before production integration

1. Freeze a normative codec profile: header validation, mode-specific fields, arithmetic coder, plane layout, coordinate bounds, and malformed-input behavior.
2. Produce golden packet sets for raster and vector from deterministic synthetic images, including packet sizes and expected decoded planes/geometry.
3. Verify the JavaScript reference encoder/decoder round-trip for those fixtures.
4. Port the decoder first and prove exact fixture compatibility; then port the encoder and compare complete packet bytes.
5. Add adversarial tests: truncated streams, invalid counts/indexes, inconsistent headers, duplicate/conflicting packet indexes, invalid vector coordinates, oversized contour/point counts, and all packet-loss subsets.
6. Only then connect completed decoded pixels to `ImageMessageEntity`. Encoded codec bytes must never be stored as display-ready image bytes.

## 9. Implementation boundary

Do not change the agreed outer transport header, CRC rules, recovery messages, pacing, or Room transfer persistence to accommodate the codec. The codec is a payload format carried inside the already-defined outer image fragments.
