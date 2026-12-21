/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.exoplayer.audio;

import static androidx.media3.exoplayer.audio.TrueHdTestUtil.slice;
import static androidx.media3.exoplayer.audio.TrueHdTestUtil.toBigEndianBytes;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Unit tests for {@link DtsPacket}. */
@RunWith(AndroidJUnit4.class)
public final class DtsPacketTest {

  private static final int IEC61937_HEADER_SIZE = 8;
  private static final int BYTE_ALIGN = 16;
  private static final int BURST_SPACING = 12;
  private static final int DEFAULT_BURST_SIZE = 32_768; // 8192 IEC 60958 frames (Pc = 0x0411)
  private static final int MAX_SINGLE_BURST_PAYLOAD_BYTES = 65_516;
  private static final int MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES = 65_498;
  private static final byte[] DTS_HD_START_CODE =
      new byte[] {0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xFE, (byte) 0xFE};
  private static final int PAYLOAD_OFFSET = IEC61937_HEADER_SIZE + DTS_HD_START_CODE.length + 2;

  @Test
  public void initialState_getByteBufferHasNoRemainingBytes() {
    DtsPacket packet = new DtsPacket();

    ByteBuffer buffer = packet.getByteBuffer();
    assertThat(buffer.isReadOnly()).isTrue();
    assertThat(buffer.isDirect()).isTrue();
    assertThat(buffer.order()).isEqualTo(ByteOrder.nativeOrder());
    assertThat(buffer.hasRemaining()).isFalse();
  }

  @Test
  public void init_unsupportedBurstSize_throwsIllegalArgumentException() {
    DtsPacket packet = new DtsPacket();

    assertThrows(IllegalArgumentException.class, () -> packet.init(100, /* burstSize= */ 0));
    assertThrows(IllegalArgumentException.class, () -> packet.init(100, /* burstSize= */ 1_024));
    assertThrows(IllegalArgumentException.class, () -> packet.init(100, /* burstSize= */ 4_000));
    assertThrows(
        IllegalArgumentException.class, () -> packet.init(100, /* burstSize= */ 131_072));
  }

  @Test
  public void init_excessiveMultiBurstSize_throwsIllegalArgumentException() {
    DtsPacket packet = new DtsPacket();

    // More than 8 bursts exceeds the IEC 61937 multi-burst limit.
    assertThrows(
        IllegalArgumentException.class,
        () -> packet.init(/* bytes= */ 600_000, DEFAULT_BURST_SIZE));
  }

  @Test
  public void init_differentBurstSizes_updatesPcFramesCode() {
    DtsPacket packet = new DtsPacket();
    byte[] payload = createPatternBytes(12, (byte) 0x10);

    // 16,384 bytes = 4096 IEC 60958 frames -> code 3 (Pc = 0x0311).
    packet.init(payload.length, /* burstSize= */ 16_384);
    ByteBuffer output = packet.append(ByteBuffer.wrap(payload));
    byte[] bigEndian = toBigEndianBytes(output);
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0311, (short) (32 - IEC61937_HEADER_SIZE)));
    output.position(output.limit());

    // 65,536 bytes = 16384 IEC 60958 frames -> code 5 (Pc = 0x0511).
    packet.init(payload.length, /* burstSize= */ 65_536);
    output = packet.append(ByteBuffer.wrap(payload));
    bigEndian = toBigEndianBytes(output);
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0511, (short) (32 - IEC61937_HEADER_SIZE)));
    output.position(output.limit());

    // Back to 32,768 bytes = 8192 IEC 60958 frames -> code 4 (Pc = 0x0411).
    packet.init(payload.length, DEFAULT_BURST_SIZE);
    output = packet.append(ByteBuffer.wrap(payload));
    bigEndian = toBigEndianBytes(output);
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0411, (short) (32 - IEC61937_HEADER_SIZE)));
  }

  @Test
  public void append_singleBurstEvenBytes_writesHeaderStartCodeLengthPayloadAndAlignmentPadding() {
    DtsPacket packet = new DtsPacket();
    byte[] payload = createPatternBytes(20, (byte) 0x10);
    packet.init(payload.length, DEFAULT_BURST_SIZE);

    ByteBuffer input = ByteBuffer.wrap(payload);
    ByteBuffer output = packet.append(input);

    assertThat(input.hasRemaining()).isFalse();
    assertThat(output.isReadOnly()).isTrue();
    assertThat(output.isDirect()).isTrue();
    assertThat(output.order()).isEqualTo(ByteOrder.nativeOrder());
    // 8 (header) + 10 (start code) + 2 (length) + 20 (payload) = 40 -> padded to 48 (16-byte align).
    assertThat(output.remaining()).isEqualTo(48);

    byte[] bigEndian = toBigEndianBytes(output);
    byte[] expectedHeader =
        Iec61937Util.getIec61937Header((short) 0x0411, (short) (48 - IEC61937_HEADER_SIZE));
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE)).isEqualTo(expectedHeader);
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE + DTS_HD_START_CODE.length, 2))
        .isEqualTo(new byte[] {0x00, 0x14});
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, payload.length)).isEqualTo(payload);
    assertThat(slice(bigEndian, PAYLOAD_OFFSET + payload.length, 8)).isEqualTo(new byte[8]);
  }

  @Test
  public void append_alreadyAlignedSingleBurst_addsNoExtraPadding() {
    DtsPacket packet = new DtsPacket();
    // 8 (header) + 10 (start code) + 2 (length) + 12 (payload) = 32 (already 16-byte aligned).
    byte[] payload = createPatternBytes(12, (byte) 0x20);
    packet.init(payload.length, DEFAULT_BURST_SIZE);

    ByteBuffer output = packet.append(ByteBuffer.wrap(payload));

    assertThat(output.remaining()).isEqualTo(32);
    byte[] bigEndian = toBigEndianBytes(output);
    byte[] expectedHeader =
        Iec61937Util.getIec61937Header((short) 0x0411, (short) (32 - IEC61937_HEADER_SIZE));
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE)).isEqualTo(expectedHeader);
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, payload.length)).isEqualTo(payload);
  }

  @Test
  public void append_singleBurstMaxCapacity_fitsInSingleBurstWithoutOverflow() {
    DtsPacket packet = new DtsPacket();
    byte[] payload = createPatternBytes(MAX_SINGLE_BURST_PAYLOAD_BYTES, (byte) 0x01);
    packet.init(payload.length, /* burstSize= */ 65_536);

    ByteBuffer input = ByteBuffer.wrap(payload);
    ByteBuffer output = packet.append(input);

    assertThat(input.hasRemaining()).isFalse();
    assertThat(output.remaining()).isEqualTo(65_536);
    byte[] bigEndian = toBigEndianBytes(output);
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header(
                (short) 0x0511, (short) (65_536 - IEC61937_HEADER_SIZE)));
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, payload.length)).isEqualTo(payload);
  }

  @Test
  public void append_bigAndLittleEndianInputs_produceIdenticalPacketBytes() {
    byte[] pattern = new byte[] {0x12, 0x34, 0x56, 0x78, (byte) 0x9A, (byte) 0xBC};
    DtsPacket bigEndianPacket = new DtsPacket();
    DtsPacket littleEndianPacket = new DtsPacket();
    bigEndianPacket.init(pattern.length, DEFAULT_BURST_SIZE);
    littleEndianPacket.init(pattern.length, DEFAULT_BURST_SIZE);

    ByteBuffer bigOutput =
        bigEndianPacket.append(ByteBuffer.wrap(pattern).order(ByteOrder.BIG_ENDIAN));
    ByteBuffer littleOutput =
        littleEndianPacket.append(ByteBuffer.wrap(pattern).order(ByteOrder.LITTLE_ENDIAN));

    assertThat(toBigEndianBytes(littleOutput)).isEqualTo(toBigEndianBytes(bigOutput));
    assertThat(slice(toBigEndianBytes(bigOutput), PAYLOAD_OFFSET, pattern.length))
        .isEqualTo(pattern);
  }

  @Test
  public void append_singleBurstOddByteCount_writesBigEndianPaddedFinalWordAndAlignsPacket() {
    DtsPacket packet = new DtsPacket();
    // 20 (overhead) + 12 (first 6 pairs) = 32 (16-byte aligned before trailing 13th byte).
    byte[] payload = createPatternBytes(13, (byte) 0x30);
    packet.init(payload.length, DEFAULT_BURST_SIZE);

    ByteBuffer input = ByteBuffer.wrap(payload);
    ByteBuffer output = packet.append(input);

    assertThat(input.hasRemaining()).isFalse();
    // 20 (overhead) + 14 (7 shorts including padded odd byte) = 34 -> padded to 48 (multiple of 16).
    assertThat(output.remaining()).isEqualTo(48);
    assertThat(output.remaining() % BYTE_ALIGN).isEqualTo(0);

    byte[] bigEndian = toBigEndianBytes(output);
    byte[] expectedHeader =
        Iec61937Util.getIec61937Header((short) 0x0411, (short) (48 - IEC61937_HEADER_SIZE));
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE)).isEqualTo(expectedHeader);
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE + DTS_HD_START_CODE.length, 2))
        .isEqualTo(new byte[] {0x00, 0x0D});
    // All 13 payload bytes match in big-endian order, followed by zero padding.
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, payload.length)).isEqualTo(payload);
    assertThat(slice(bigEndian, PAYLOAD_OFFSET + payload.length, 48 - PAYLOAD_OFFSET - 13))
        .isEqualTo(new byte[48 - PAYLOAD_OFFSET - 13]);
  }

  @Test
  public void append_emptyInputBuffer_returnsEmptyOutputBuffer() {
    DtsPacket packet = new DtsPacket();
    packet.init(16, DEFAULT_BURST_SIZE);

    ByteBuffer output = packet.append(ByteBuffer.allocate(0));

    assertThat(output.hasRemaining()).isFalse();
  }

  @Test
  public void append_whilePreviousOutputUnconsumed_returnsExistingBufferWithoutConsumingInput() {
    DtsPacket packet = new DtsPacket();
    byte[] firstPayload = createPatternBytes(16, (byte) 0x11);
    packet.init(firstPayload.length, DEFAULT_BURST_SIZE);

    ByteBuffer firstOutput = packet.append(ByteBuffer.wrap(firstPayload));
    assertThat(firstOutput.hasRemaining()).isTrue();
    int expectedRemaining = firstOutput.remaining();

    // Calling append again before draining firstOutput does not consume the new buffer.
    ByteBuffer secondInput = ByteBuffer.wrap(createPatternBytes(16, (byte) 0x22));
    ByteBuffer retryOutput = packet.append(secondInput);

    assertThat(retryOutput).isSameInstanceAs(firstOutput);
    assertThat(retryOutput.remaining()).isEqualTo(expectedRemaining);
    assertThat(secondInput.position()).isEqualTo(0);
  }

  @Test
  public void append_consecutiveSingleBurstPackets_reusesStartCodeAndOverwritesPayload() {
    DtsPacket packet = new DtsPacket();
    byte[] firstPayload = new byte[40];
    Arrays.fill(firstPayload, (byte) 0xAA);
    packet.init(firstPayload.length, DEFAULT_BURST_SIZE);
    ByteBuffer firstOutput = packet.append(ByteBuffer.wrap(firstPayload));
    // Drain the first output buffer.
    firstOutput.position(firstOutput.limit());

    byte[] secondPayload = createPatternBytes(12, (byte) 0x50);
    packet.init(secondPayload.length, DEFAULT_BURST_SIZE);
    ByteBuffer secondOutput = packet.append(ByteBuffer.wrap(secondPayload));

    assertThat(secondOutput.remaining()).isEqualTo(32);
    byte[] bigEndian = toBigEndianBytes(secondOutput);
    byte[] expectedHeader =
        Iec61937Util.getIec61937Header((short) 0x0411, (short) (32 - IEC61937_HEADER_SIZE));
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE)).isEqualTo(expectedHeader);
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE + DTS_HD_START_CODE.length, 2))
        .isEqualTo(new byte[] {0x00, 0x0C});
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, secondPayload.length)).isEqualTo(secondPayload);
  }

  @Test
  public void append_multiBurstPayload_splitsAcrossBurstsWithMbControlAndSpacing() {
    DtsPacket packet = new DtsPacket();
    int secondBurstBytes = 100;
    byte[] payload =
        createPatternBytes(MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES + secondBurstBytes, (byte) 0x05);
    // 65,536 bytes / 4 = 16,384 frames; 2 bursts -> 8,192 frames per burst (code 4) + 0x0800 -> 0x0C11.
    packet.init(payload.length, /* burstSize= */ 65_536);

    ByteBuffer input = ByteBuffer.wrap(payload);

    // Burst 0: full multiPayload (65,498 bytes) + 9 (hdr+mbControl) + 12 (start+len) = 65,519
    // aligned to 65,520 (+1) + 12 (burst spacing) = 65,532 bytes.
    ByteBuffer burst0 = packet.append(input);
    assertThat(input.remaining()).isEqualTo(secondBurstBytes);
    assertThat(burst0.remaining()).isEqualTo(65_532);
    byte[] burst0Raw = drainToBytes(burst0);

    byte[] burst0Header = toBigEndianBytes(slice(burst0Raw, 0, IEC61937_HEADER_SIZE));
    assertThat(burst0Header)
        .isEqualTo(
            Iec61937Util.getIec61937Header(
                (short) 0x0C11, (short) (65_520 - IEC61937_HEADER_SIZE)));
    // MBControl: maxBurstCode=1 (bits 7..5), burstIndex=0 (bits 4..2), delayFactorCode=1 (bits 1..0).
    assertThat(burst0Raw[IEC61937_HEADER_SIZE]).isEqualTo((byte) 0x21);
    byte[] burst0Body =
        toBigEndianBytes(slice(burst0Raw, IEC61937_HEADER_SIZE + 1, 12 + MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES));
    assertThat(slice(burst0Body, 0, DTS_HD_START_CODE.length)).isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(burst0Body, DTS_HD_START_CODE.length, 2))
        .isEqualTo(
            new byte[] {
              (byte) (MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES >> 8),
              (byte) MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES
            });
    assertThat(slice(burst0Body, 12, MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES))
        .isEqualTo(slice(payload, 0, MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES));
    // Trailing alignment (1) + burst spacing (12) = 13 zero bytes.
    assertThat(slice(burst0Raw, 65_519, 1 + BURST_SPACING)).isEqualTo(new byte[1 + BURST_SPACING]);

    // Burst 1: 100 bytes + 9 + 12 = 121 -> aligned to 128 (+7) + 12 (burst spacing) = 140 bytes.
    ByteBuffer burst1 = packet.append(input);
    assertThat(input.hasRemaining()).isFalse();
    assertThat(burst1.remaining()).isEqualTo(140);
    byte[] burst1Raw = drainToBytes(burst1);

    byte[] burst1Header = toBigEndianBytes(slice(burst1Raw, 0, IEC61937_HEADER_SIZE));
    assertThat(burst1Header)
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0C11, (short) (128 - IEC61937_HEADER_SIZE)));
    // MBControl: maxBurstCode=1, burstIndex=1 -> (1 << 5) | (1 << 2) | 1 = 0x25.
    assertThat(burst1Raw[IEC61937_HEADER_SIZE]).isEqualTo((byte) 0x25);
    byte[] burst1Body =
        toBigEndianBytes(slice(burst1Raw, IEC61937_HEADER_SIZE + 1, 12 + secondBurstBytes));
    assertThat(slice(burst1Body, 0, DTS_HD_START_CODE.length)).isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(burst1Body, DTS_HD_START_CODE.length, 2))
        .isEqualTo(new byte[] {0x00, (byte) secondBurstBytes});
    assertThat(slice(burst1Body, 12, secondBurstBytes))
        .isEqualTo(slice(payload, MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES, secondBurstBytes));
    assertThat(slice(burst1Raw, 121, 7 + BURST_SPACING)).isEqualTo(new byte[7 + BURST_SPACING]);

    // No further bursts remaining.
    assertThat(packet.append(input).hasRemaining()).isFalse();
  }

  @Test
  public void append_transitionFromMultiBurstBackToSingleBurst_clearsFlagAndRestoresStartCode() {
    DtsPacket packet = new DtsPacket();
    // Run a single-burst first so singlePayload has a non-zero position before switching.
    byte[] initialSingle = createPatternBytes(32, (byte) 0x10);
    packet.init(initialSingle.length, DEFAULT_BURST_SIZE);
    drainToBytes(packet.append(ByteBuffer.wrap(initialSingle)));

    // Switch to multi-burst and drain all bursts.
    byte[] multiPayload =
        createPatternBytes(MAX_MULTI_BURST_PAYLOAD_PER_BURST_BYTES + 40, (byte) 0x20);
    packet.init(multiPayload.length, /* burstSize= */ 65_536);
    ByteBuffer multiInput = ByteBuffer.wrap(multiPayload);
    while (multiInput.hasRemaining()) {
      drainToBytes(packet.append(multiInput));
    }

    // Switch back to single-burst.
    byte[] finalSingle = createPatternBytes(12, (byte) 0x70);
    packet.init(finalSingle.length, DEFAULT_BURST_SIZE);
    ByteBuffer singleOutput = packet.append(ByteBuffer.wrap(finalSingle));

    assertThat(singleOutput.remaining()).isEqualTo(32);
    byte[] bigEndian = toBigEndianBytes(singleOutput);
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0411, (short) (32 - IEC61937_HEADER_SIZE)));
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE + DTS_HD_START_CODE.length, 2))
        .isEqualTo(new byte[] {0x00, 0x0C});
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, finalSingle.length)).isEqualTo(finalSingle);
  }

  @Test
  public void reset_clearsUnconsumedOutputAndRestoresDefaultPc() {
    DtsPacket packet = new DtsPacket();
    packet.init(20, /* burstSize= */ 16_384);
    ByteBuffer unconsumed = packet.append(ByteBuffer.wrap(createPatternBytes(20, (byte) 0x40)));
    assertThat(unconsumed.hasRemaining()).isTrue();

    packet.reset();
    assertThat(packet.getByteBuffer().hasRemaining()).isFalse();

    byte[] afterReset = createPatternBytes(12, (byte) 0x60);
    packet.init(afterReset.length, DEFAULT_BURST_SIZE);
    ByteBuffer output = packet.append(ByteBuffer.wrap(afterReset));

    assertThat(output.remaining()).isEqualTo(32);
    byte[] bigEndian = toBigEndianBytes(output);
    assertThat(slice(bigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0411, (short) (32 - IEC61937_HEADER_SIZE)));
    assertThat(slice(bigEndian, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(bigEndian, PAYLOAD_OFFSET, afterReset.length)).isEqualTo(afterReset);
  }

  private static byte[] drainToBytes(ByteBuffer buffer) {
    byte[] bytes = new byte[buffer.remaining()];
    buffer.get(bytes);
    return bytes;
  }

  private static byte[] createPatternBytes(int length, byte startValue) {
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) {
      bytes[i] = (byte) (startValue + i);
    }
    return bytes;
  }
}
