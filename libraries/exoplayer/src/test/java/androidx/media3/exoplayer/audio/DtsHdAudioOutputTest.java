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
import static androidx.media3.exoplayer.audio.TrueHdTestUtil.toInputBuffer;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import androidx.annotation.NonNull;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig;
import androidx.media3.test.utils.FakeClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.shadows.ShadowAudioTrack;

/** Unit tests for {@link DtsHdAudioOutput}. */
@RunWith(AndroidJUnit4.class)
public final class DtsHdAudioOutputTest {

  private static final int DTS_SYNC = 0x7FFE8001;
  private static final int DTS_EXT = 0x64582025;
  private static final int IEC61937_HEADER_SIZE = 8;
  private static final byte[] DTS_HD_START_CODE =
      new byte[] {0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xFE, (byte) 0xFE};
  private static final int PAYLOAD_OFFSET = IEC61937_HEADER_SIZE + DTS_HD_START_CODE.length + 2;
  private static final int BURST_PERIOD_48K_512_BYTES = 32_768;

  private final FakeClock clock =
      new FakeClock(/* initialTimeMs= */ 0, /* isAutoAdvancing= */ true);
  private final ByteArrayOutputStream trackWrittenData = new ByteArrayOutputStream();
  private final ShadowAudioTrack.OnAudioDataWrittenListener audioDataListener =
      (audioTrack, audioData, format) -> {
        if (format.getEncoding() == AudioFormat.ENCODING_IEC61937) {
          trackWrittenData.write(audioData, 0, audioData.length);
        }
      };

  @Before
  public void setUp() {
    ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_IEC61937);
    ShadowAudioTrack.addAudioDataListener(audioDataListener);
  }

  @After
  public void tearDown() {
    ShadowAudioTrack.removeAudioDataListener(audioDataListener);
  }

  @Test
  public void create_withNonDtsHdEncoding_throws() {
    OutputConfig config =
        createDtsHdConfig(/* sampleRate= */ 48_000).buildUpon().setEncoding(C.ENCODING_AC3).build();

    assertThrows(
        IllegalArgumentException.class,
        () -> DtsHdAudioOutput.create(config, /* capabilityChangeListener= */ null, clock));
  }

  @Test
  public void create_48KhzStream_usesIec61937TrackAt192Khz() throws Exception {
    DtsHdAudioOutput output = createOutput(/* sampleRate= */ 48_000);

    AudioFormat format = writeSingleFrameAndCaptureFormat(output);

    assertThat(format.getEncoding()).isEqualTo(AudioFormat.ENCODING_IEC61937);
    assertThat(format.getSampleRate()).isEqualTo(192_000);
    assertThat(format.getChannelCount()).isEqualTo(8);
    output.release();
  }

  @Test
  public void create_44_1KhzStream_usesIec61937TrackAt176_4Khz() throws Exception {
    DtsHdAudioOutput output = createOutput(/* sampleRate= */ 44_100);

    AudioFormat format = writeSingleFrameAndCaptureFormat(output);

    assertThat(format.getEncoding()).isEqualTo(AudioFormat.ENCODING_IEC61937);
    assertThat(format.getSampleRate()).isEqualTo(176_400);
    assertThat(format.getChannelCount()).isEqualTo(8);
    output.release();
  }

  @Test
  public void getSampleRate_returnsDtsHdSampleRate() throws Exception {
    DtsHdAudioOutput output = createOutput(/* sampleRate= */ 96_000);

    assertThat(output.getSampleRate()).isEqualTo(96_000);
    output.release();
  }

  @Test
  public void isOffloadedPlayback_returnsFalse() throws Exception {
    DtsHdAudioOutput output = createOutput(/* sampleRate= */ 48_000);

    assertThat(output.isOffloadedPlayback()).isFalse();
    output.release();
  }

  @Test
  public void getBufferSizeInFrames_scalesFromIecSampleRateToDtsHdSampleRate() {
    RecordingAudioOutput underlying48k = new RecordingAudioOutput(/* bufferSizeInFrames= */ 16_000);
    DtsHdAudioOutput output48k = new DtsHdAudioOutput(underlying48k, /* frequency= */ 48_000);
    assertThat(output48k.getBufferSizeInFrames()).isEqualTo(4_000);

    RecordingAudioOutput underlying96k = new RecordingAudioOutput(/* bufferSizeInFrames= */ 16_000);
    DtsHdAudioOutput output96k = new DtsHdAudioOutput(underlying96k, /* frequency= */ 96_000);
    assertThat(output96k.getBufferSizeInFrames()).isEqualTo(8_000);

    RecordingAudioOutput underlying44k = new RecordingAudioOutput(/* bufferSizeInFrames= */ 16_000);
    DtsHdAudioOutput output44k = new DtsHdAudioOutput(underlying44k, /* frequency= */ 44_100);
    assertThat(output44k.getBufferSizeInFrames()).isEqualTo(4_000);
  }

  @Test
  public void limitToAccessUnit_singleCoreFrame_returnsSampleBlocksAndLimitsBuffer() {
    DtsHdAudioOutput output = new DtsHdAudioOutput(new RecordingAudioOutput(), 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x33);
    ByteBuffer buffer = ByteBuffer.wrap(core);

    int sampleBlocks = output.limitToAccessUnit(buffer);

    assertThat(sampleBlocks).isEqualTo(512);
    assertThat(buffer.position()).isEqualTo(0);
    assertThat(buffer.limit()).isEqualTo(100);
  }

  @Test
  public void limitToAccessUnit_coreWithShortHeaderExtension_includesExtension() {
    DtsHdAudioOutput output = new DtsHdAudioOutput(new RecordingAudioOutput(), 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 96, /* sampleBlocks= */ 512, (byte) 0x22);
    byte[] ext =
        createDtsExtensionFrame(/* size= */ 128, /* longHeader= */ false, (byte) 0x44);
    ByteBuffer buffer = ByteBuffer.wrap(concat(core, ext));

    int sampleBlocks = output.limitToAccessUnit(buffer);

    assertThat(sampleBlocks).isEqualTo(512);
    assertThat(buffer.position()).isEqualTo(0);
    assertThat(buffer.limit()).isEqualTo(core.length + ext.length);
  }

  @Test
  public void limitToAccessUnit_coreWithLongHeaderExtension_includesExtension() {
    DtsHdAudioOutput output = new DtsHdAudioOutput(new RecordingAudioOutput(), 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 96, /* sampleBlocks= */ 1024, (byte) 0x22);
    byte[] ext =
        createDtsExtensionFrame(/* size= */ 200, /* longHeader= */ true, (byte) 0x55);
    ByteBuffer buffer = ByteBuffer.wrap(concat(core, ext));

    int sampleBlocks = output.limitToAccessUnit(buffer);

    assertThat(sampleBlocks).isEqualTo(1024);
    assertThat(buffer.position()).isEqualTo(0);
    assertThat(buffer.limit()).isEqualTo(core.length + ext.length);
  }

  @Test
  public void limitToAccessUnit_coreWithMultipleExtensionsAndNextAccessUnit_stopsAtNextDtsSync() {
    DtsHdAudioOutput output = new DtsHdAudioOutput(new RecordingAudioOutput(), 48_000);
    byte[] core1 = createDtsCoreFrame(/* size= */ 80, /* sampleBlocks= */ 512, (byte) 0x11);
    byte[] ext1 = createDtsExtensionFrame(/* size= */ 60, /* longHeader= */ false, (byte) 0x22);
    byte[] ext2 = createDtsExtensionFrame(/* size= */ 70, /* longHeader= */ true, (byte) 0x33);
    byte[] core2 = createDtsCoreFrame(/* size= */ 80, /* sampleBlocks= */ 512, (byte) 0x44);
    ByteBuffer buffer = ByteBuffer.wrap(concat(core1, ext1, ext2, core2));

    int sampleBlocks = output.limitToAccessUnit(buffer);

    assertThat(sampleBlocks).isEqualTo(512);
    assertThat(buffer.position()).isEqualTo(0);
    assertThat(buffer.limit()).isEqualTo(core1.length + ext1.length + ext2.length);
  }

  @Test
  public void limitToAccessUnit_errorCases_returnsExpectedErrorCodes() {
    DtsHdAudioOutput output = new DtsHdAudioOutput(new RecordingAudioOutput(), 48_000);

    // Fewer than 8 bytes remaining -> -1.
    assertThat(output.limitToAccessUnit(ByteBuffer.allocate(6))).isEqualTo(-1);

    // Invalid core sync word -> -10.
    byte[] badSync = new byte[32];
    assertThat(output.limitToAccessUnit(ByteBuffer.wrap(badSync))).isEqualTo(-10);

    // Trailing bytes too short for an extension header (size + 10 > remaining) -> -2.
    byte[] core = createDtsCoreFrame(/* size= */ 64, /* sampleBlocks= */ 512, (byte) 0x11);
    assertThat(output.limitToAccessUnit(ByteBuffer.wrap(concat(core, new byte[6])))).isEqualTo(-2);

    // Extension header claims more bytes than remaining -> -3.
    byte[] fullExt = createDtsExtensionFrame(/* size= */ 100, /* longHeader= */ false, (byte) 0x22);
    byte[] truncatedExt = Arrays.copyOf(fullExt, 40);
    assertThat(output.limitToAccessUnit(ByteBuffer.wrap(concat(core, truncatedExt)))).isEqualTo(-3);

    // Unexpected sync word after core frame -> -11.
    assertThat(output.limitToAccessUnit(ByteBuffer.wrap(concat(core, new byte[20]))))
        .isEqualTo(-11);
  }

  @Test
  public void write_singleCoreAccessUnit_writesIec61937BurstAndZeroPaddingToBurstPeriod()
      throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x5A);
    ByteBuffer input = toInputBuffer(core);

    assertThat(output.write(input, /* encodedAccessUnitCount= */ 1, /* presentationTimeUs= */ 500_000L))
        .isTrue();
    assertThat(input.hasRemaining()).isFalse();

    byte[] allWritten = recordingOutput.getAllWrittenBytes();
    assertThat(allWritten).hasLength(BURST_PERIOD_48K_512_BYTES);
    assertThat(recordingOutput.ptsUsList.get(0)).isEqualTo(500_000L);

    // First write is the IEC 61937 DTS-HD burst: 20 (overhead) + 100 (core) = 120 -> 128 bytes.
    byte[] firstChunk = recordingOutput.chunks.get(0);
    assertThat(firstChunk).hasLength(128);
    byte[] burstBigEndian = toBigEndianBytes(firstChunk);
    byte[] expectedHeader =
        Iec61937Util.getIec61937Header((short) 0x0411, (short) (128 - IEC61937_HEADER_SIZE));
    assertThat(slice(burstBigEndian, 0, IEC61937_HEADER_SIZE)).isEqualTo(expectedHeader);
    assertThat(slice(burstBigEndian, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(burstBigEndian, PAYLOAD_OFFSET, core.length)).isEqualTo(core);

    // Remaining bytes up to 32,768 fit in a single zero-padding write.
    assertThat(recordingOutput.chunks).hasSize(2);
    assertThat(recordingOutput.chunks.get(1)).hasLength(BURST_PERIOD_48K_512_BYTES - 128);
    assertThat(slice(allWritten, 128, BURST_PERIOD_48K_512_BYTES - 128))
        .isEqualTo(new byte[BURST_PERIOD_48K_512_BYTES - 128]);
    assertChunkPtsProgression(recordingOutput, /* basePtsUs= */ 500_000L, /* frequency= */ 48_000);
  }

  @Test
  public void write_multipleAccessUnitsWithExtensions_writesEachAccessUnitAtBurstPeriod()
      throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] au1 =
        concat(
            createDtsCoreFrame(/* size= */ 80, /* sampleBlocks= */ 512, (byte) 0x11),
            createDtsExtensionFrame(/* size= */ 120, /* longHeader= */ false, (byte) 0x22));
    byte[] au2 =
        concat(
            createDtsCoreFrame(/* size= */ 80, /* sampleBlocks= */ 512, (byte) 0x33),
            createDtsExtensionFrame(/* size= */ 140, /* longHeader= */ true, (byte) 0x44));
    ByteBuffer input = toInputBuffer(au1, au2);

    assertThat(output.write(input, /* encodedAccessUnitCount= */ 2, /* presentationTimeUs= */ 1_000L))
        .isTrue();
    assertThat(input.hasRemaining()).isFalse();

    byte[] allWritten = recordingOutput.getAllWrittenBytes();
    assertThat(allWritten).hasLength(2 * BURST_PERIOD_48K_512_BYTES);

    byte[] burst1 = toBigEndianBytes(slice(allWritten, 0, 224));
    assertThat(slice(burst1, PAYLOAD_OFFSET, au1.length)).isEqualTo(au1);
    byte[] burst2 = toBigEndianBytes(slice(allWritten, BURST_PERIOD_48K_512_BYTES, 240));
    assertThat(slice(burst2, PAYLOAD_OFFSET, au2.length)).isEqualTo(au2);

    // 512 samples at 48 kHz = 10,666 us (truncated), and every chunk advances by bytesWritten.
    assertChunkPtsProgression(recordingOutput, /* basePtsUs= */ 1_000L, /* frequency= */ 48_000);
    // AU1 = 1 burst chunk (224B) + 1 padding chunk (32,544B) -> AU2 burst is at chunk index 2.
    assertThat(recordingOutput.chunks).hasSize(4);
    assertThat(recordingOutput.ptsUsList.get(2)).isEqualTo(1_000L + 10_666L);
  }

  @Test
  public void write_unsetPresentationTime_passesTimeUnsetForAllChunks() throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x4C);

    assertThat(output.write(toInputBuffer(core), 1, C.TIME_UNSET)).isTrue();

    assertThat(recordingOutput.ptsUsList).isNotEmpty();
    for (long ptsUs : recordingOutput.ptsUsList) {
      assertThat(ptsUs).isEqualTo(C.TIME_UNSET);
    }
  }

  @Test
  public void write_44_1KhzAnd96KhzStreams_useExpectedBurstPeriodsAndHeaders() throws Exception {
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x3A);

    RecordingAudioOutput output44kRecording = new RecordingAudioOutput();
    DtsHdAudioOutput output44k = new DtsHdAudioOutput(output44kRecording, /* frequency= */ 44_100);
    assertThat(output44k.write(toInputBuffer(core), 1, 10_000L)).isTrue();
    // 176_400 * 16 / 44_100 * 512 = 32_768 bytes (8192 IEC 60958 frames -> Pc = 0x0411).
    assertThat(output44kRecording.getAllWrittenBytes()).hasLength(32_768);
    assertThat(slice(toBigEndianBytes(output44kRecording.chunks.get(0)), 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0411, (short) (128 - IEC61937_HEADER_SIZE)));
    assertChunkPtsProgression(output44kRecording, /* basePtsUs= */ 10_000L, /* frequency= */ 44_100);

    RecordingAudioOutput output96kRecording = new RecordingAudioOutput();
    DtsHdAudioOutput output96k = new DtsHdAudioOutput(output96kRecording, /* frequency= */ 96_000);
    assertThat(output96k.write(toInputBuffer(core), 1, 20_000L)).isTrue();
    // 192_000 * 16 / 96_000 * 512 = 16_384 bytes (4096 IEC 60958 frames -> Pc = 0x0311).
    assertThat(output96kRecording.getAllWrittenBytes()).hasLength(16_384);
    assertThat(slice(toBigEndianBytes(output96kRecording.chunks.get(0)), 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0311, (short) (128 - IEC61937_HEADER_SIZE)));
    assertChunkPtsProgression(output96kRecording, /* basePtsUs= */ 20_000L, /* frequency= */ 96_000);
  }

  @Test
  public void write_1024SampleBlocks_avoidsIntOverflowAndWritesFullBurstPeriod() throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 1024, (byte) 0x6B);

    assertThat(output.write(toInputBuffer(core), 1, 250_000L)).isTrue();

    // 3_072_000 / 48_000 * 1024 = 65_536 bytes (16384 IEC 60958 frames -> Pc = 0x0511).
    byte[] allWritten = recordingOutput.getAllWrittenBytes();
    assertThat(allWritten).hasLength(65_536);
    byte[] firstChunk = recordingOutput.chunks.get(0);
    assertThat(firstChunk).hasLength(128);
    byte[] burstBigEndian = toBigEndianBytes(firstChunk);
    assertThat(slice(burstBigEndian, 0, IEC61937_HEADER_SIZE))
        .isEqualTo(
            Iec61937Util.getIec61937Header((short) 0x0511, (short) (128 - IEC61937_HEADER_SIZE)));
    assertThat(slice(burstBigEndian, PAYLOAD_OFFSET, core.length)).isEqualTo(core);
    // 65,408 bytes of padding spans two writes: 32,768 + 32,640.
    assertThat(recordingOutput.chunks).hasSize(3);
    assertThat(recordingOutput.chunks.get(1)).hasLength(32_768);
    assertThat(recordingOutput.chunks.get(2)).hasLength(32_640);
    assertThat(slice(allWritten, 128, 65_536 - 128)).isEqualTo(new byte[65_536 - 128]);
    assertChunkPtsProgression(recordingOutput, /* basePtsUs= */ 250_000L, /* frequency= */ 48_000);
  }

  @Test
  public void write_multiBurstAccessUnit_writesMultipleBurstsAndPadsToBurstPeriod()
      throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 2048, (byte) 0x1A);
    byte[] ext = createDtsExtensionFrame(/* size= */ 66_000, /* longHeader= */ true, (byte) 0x2B);
    byte[] accessUnit = concat(core, ext);
    ByteBuffer input = toInputBuffer(accessUnit);

    assertThat(output.write(input, /* encodedAccessUnitCount= */ 1, /* presentationTimeUs= */ 500L))
        .isTrue();
    assertThat(input.hasRemaining()).isFalse();

    // 3_072_000 / 48_000 * 2048 = 131_072 bytes total burst period.
    byte[] allWritten = recordingOutput.getAllWrittenBytes();
    assertThat(allWritten).hasLength(131_072);

    // Burst 0: full multi-burst packet (65,532 bytes), Pc = 0x0D11 (16384 frames + multi-burst).
    byte[] burst0 = recordingOutput.chunks.get(0);
    assertThat(burst0).hasLength(65_532);
    assertThat(slice(toBigEndianBytes(slice(burst0, 0, IEC61937_HEADER_SIZE)), 0, 8))
        .isEqualTo(
            Iec61937Util.getIec61937Header(
                (short) 0x0D11, (short) (65_520 - IEC61937_HEADER_SIZE)));
    assertThat(burst0[IEC61937_HEADER_SIZE]).isEqualTo((byte) 0x21);

    // Burst 1: remaining 602 bytes -> 9 + 12 + 602 = 623 -> aligned 624 + 12 spacing = 636 bytes.
    byte[] burst1 = recordingOutput.chunks.get(1);
    assertThat(burst1).hasLength(636);
    assertThat(burst1[IEC61937_HEADER_SIZE]).isEqualTo((byte) 0x25);

    // Remaining bytes after both bursts are zero padding.
    int totalBurstBytes = burst0.length + burst1.length;
    assertThat(slice(allWritten, totalBurstBytes, 131_072 - totalBurstBytes))
        .isEqualTo(new byte[131_072 - totalBurstBytes]);
    assertChunkPtsProgression(recordingOutput, /* basePtsUs= */ 500L, /* frequency= */ 48_000);
  }

  @Test
  public void write_whenUnderlyingOutputRejectsBurstAndPadding_resumesIdenticallyToUnstalledRun()
      throws Exception {
    byte[] au1 =
        concat(
            createDtsCoreFrame(/* size= */ 80, /* sampleBlocks= */ 512, (byte) 0x12),
            createDtsExtensionFrame(/* size= */ 100, /* longHeader= */ false, (byte) 0x34));
    byte[] au2 =
        concat(
            createDtsCoreFrame(/* size= */ 80, /* sampleBlocks= */ 512, (byte) 0x56),
            createDtsExtensionFrame(/* size= */ 100, /* longHeader= */ true, (byte) 0x78));

    // Unstalled reference run.
    RecordingAudioOutput referenceOutput = new RecordingAudioOutput();
    DtsHdAudioOutput reference = new DtsHdAudioOutput(referenceOutput, /* frequency= */ 48_000);
    assertThat(reference.write(toInputBuffer(au1, au2), 2, 100_000L)).isTrue();

    // Stalled run that rejects every other write call (both burst writes and padding writes).
    RecordingAudioOutput stalledOutput = new RecordingAudioOutput();
    stalledOutput.acceptWrites = false;
    DtsHdAudioOutput stalled = new DtsHdAudioOutput(stalledOutput, /* frequency= */ 48_000);
    ByteBuffer input = toInputBuffer(au1, au2);
    int falseReturns = 0;
    while (!stalled.write(input, 2, 100_000L)) {
      falseReturns++;
      assertThat(input.hasRemaining()).isTrue();
      stalledOutput.acceptWrites = true;
      // After accepting one write, stall again on the following call.
      stalledOutput.stallAfterNextWrite = true;
    }

    assertThat(falseReturns).isGreaterThan(2);
    assertThat(input.hasRemaining()).isFalse();
    assertThat(stalledOutput.getAllWrittenBytes()).isEqualTo(referenceOutput.getAllWrittenBytes());
    assertThat(stalledOutput.ptsUsList).isEqualTo(referenceOutput.ptsUsList);
  }

  @Test
  public void write_malformedBuffers_discardsRemainderAndReturnsTrue() throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);

    // Too short (< 8 bytes).
    ByteBuffer shortBuf = ByteBuffer.allocateDirect(4);
    assertThat(output.write(shortBuf, 1, 0)).isTrue();
    assertThat(shortBuf.hasRemaining()).isFalse();

    // Missing DTS sync (-10).
    ByteBuffer badSync = toInputBuffer(new byte[32]);
    assertThat(output.write(badSync, 1, 0)).isTrue();
    assertThat(badSync.hasRemaining()).isFalse();

    // Truncated extension header (-2).
    byte[] core = createDtsCoreFrame(/* size= */ 64, /* sampleBlocks= */ 512, (byte) 0x11);
    ByteBuffer shortExt = toInputBuffer(concat(core, new byte[6]));
    assertThat(output.write(shortExt, 1, 0)).isTrue();
    assertThat(shortExt.hasRemaining()).isFalse();

    // Extension length overrun (-3).
    byte[] fullExt = createDtsExtensionFrame(/* size= */ 100, /* longHeader= */ false, (byte) 0x22);
    ByteBuffer overrunExt = toInputBuffer(concat(core, Arrays.copyOf(fullExt, 40)));
    assertThat(output.write(overrunExt, 1, 0)).isTrue();
    assertThat(overrunExt.hasRemaining()).isFalse();

    // Unexpected sync word after core frame (-11).
    ByteBuffer unexpectedTrailingSync = toInputBuffer(concat(core, new byte[20]));
    assertThat(output.write(unexpectedTrailingSync, 1, 0)).isTrue();
    assertThat(unexpectedTrailingSync.hasRemaining()).isFalse();

    assertThat(recordingOutput.chunks).isEmpty();
  }

  @Test
  public void flush_resetsStateAndBasePtsUsAndDelegatesFlush() throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    recordingOutput.acceptWrites = false;
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core1 = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x11);
    assertThat(output.write(toInputBuffer(core1), 1, 100_000L)).isFalse();

    recordingOutput.acceptWrites = true;
    output.flush();

    assertThat(recordingOutput.flushCount).isEqualTo(1);
    assertThat(recordingOutput.chunks).isEmpty();

    // Subsequent write starts cleanly with a new access unit and new basePtsUs.
    byte[] core2 = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x77);
    assertThat(output.write(toInputBuffer(core2), 1, 200_000L)).isTrue();
    assertThat(recordingOutput.ptsUsList.get(0)).isEqualTo(200_000L);
    byte[] allWritten = recordingOutput.getAllWrittenBytes();
    assertThat(allWritten).hasLength(BURST_PERIOD_48K_512_BYTES);
    byte[] burstBigEndian = toBigEndianBytes(slice(allWritten, 0, 128));
    assertThat(slice(burstBigEndian, PAYLOAD_OFFSET, core2.length)).isEqualTo(core2);
  }

  @Test
  public void stop_writesPendingPackedBurstToUnderlyingOutputAndResetsState() throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    recordingOutput.acceptWrites = false;
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core1 = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x22);
    // Underlying output rejects write, leaving the packed IEC 61937 burst pending in DtsPacket.
    assertThat(output.write(toInputBuffer(core1), 1, 100_000L)).isFalse();
    assertThat(recordingOutput.chunks).isEmpty();

    recordingOutput.acceptWrites = true;
    output.stop();

    assertThat(recordingOutput.stopCount).isEqualTo(1);
    assertThat(recordingOutput.chunks).hasSize(1);
    assertThat(recordingOutput.ptsUsList.get(0)).isEqualTo(100_000L);
    byte[] flushedBurst = toBigEndianBytes(recordingOutput.chunks.get(0));
    assertThat(flushedBurst).hasLength(128);
    assertThat(slice(flushedBurst, PAYLOAD_OFFSET, core1.length)).isEqualTo(core1);

    // Subsequent write after stop starts cleanly with new basePtsUs.
    byte[] core2 = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x88);
    assertThat(output.write(toInputBuffer(core2), 1, 300_000L)).isTrue();
    assertThat(recordingOutput.ptsUsList.get(1)).isEqualTo(300_000L);
  }

  @Test
  public void release_delegatesRelease() throws Exception {
    RecordingAudioOutput recordingOutput = new RecordingAudioOutput();
    DtsHdAudioOutput output = new DtsHdAudioOutput(recordingOutput, /* frequency= */ 48_000);
    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x22);
    assertThat(output.write(toInputBuffer(core), 1, 0)).isTrue();

    output.release();

    assertThat(recordingOutput.releaseCount).isEqualTo(1);
  }

  @Test
  public void write_tunneling_writesAvSyncHeaderAndDtsHdBurst() throws Exception {
    OutputConfig config =
        createDtsHdConfig(/* sampleRate= */ 48_000)
            .buildUpon()
            .setIsTunneling(true)
            .setAudioSessionId(1234)
            .build();
    DtsHdAudioOutput output =
        DtsHdAudioOutput.create(config, /* capabilityChangeListener= */ null, clock);
    output.play();

    byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x5A);
    assertThat(output.write(toInputBuffer(core), 1, 1_000_000L)).isTrue();

    byte[] written = trackWrittenData.toByteArray();
    int headerSize = 32;
    assertThat(written.length).isGreaterThan(headerSize + 128);
    ByteBuffer header = ByteBuffer.wrap(written, 0, headerSize).order(ByteOrder.BIG_ENDIAN);
    assertThat(header.getInt(0)).isEqualTo(0x55550002);
    assertThat(header.getInt(4)).isEqualTo(128);
    assertThat(header.getLong(8)).isEqualTo(1_000_000_000L);
    byte[] burst = toBigEndianBytes(slice(written, headerSize, 128));
    assertThat(slice(burst, IEC61937_HEADER_SIZE, DTS_HD_START_CODE.length))
        .isEqualTo(DTS_HD_START_CODE);
    assertThat(slice(burst, PAYLOAD_OFFSET, core.length)).isEqualTo(core);
    output.release();
  }

  private DtsHdAudioOutput createOutput(int sampleRate) throws Exception {
    return DtsHdAudioOutput.create(
        createDtsHdConfig(sampleRate), /* capabilityChangeListener= */ null, clock);
  }

  private static OutputConfig createDtsHdConfig(int sampleRate) {
    return new OutputConfig.Builder()
        .setEncoding(C.ENCODING_DTS_HD)
        .setSampleRate(sampleRate)
        .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
        .setBufferSize(384_000)
        .setAudioAttributes(AudioAttributes.DEFAULT)
        .build();
  }

  private AudioFormat writeSingleFrameAndCaptureFormat(DtsHdAudioOutput output) throws Exception {
    AudioFormat[] format = new AudioFormat[1];
    ShadowAudioTrack.OnAudioDataWrittenListener formatListener =
        (audioTrack, audioData, audioFormat) -> format[0] = audioFormat;
    ShadowAudioTrack.addAudioDataListener(formatListener);
    try {
      output.play();
      byte[] core = createDtsCoreFrame(/* size= */ 100, /* sampleBlocks= */ 512, (byte) 0x33);
      output.write(toInputBuffer(core), 1, 0);
    } finally {
      ShadowAudioTrack.removeAudioDataListener(formatListener);
    }
    assertThat(format[0]).isNotNull();
    return format[0];
  }

  /** Creates a synthetic DTS core frame with valid sync word, sampleBlocks, and frame size. */
  private static byte[] createDtsCoreFrame(int size, int sampleBlocks, byte fill) {
    byte[] data = new byte[size];
    Arrays.fill(data, fill);
    int nblks = (sampleBlocks / 32) - 1;
    int fsize = size - 1;
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
    bb.putInt(0, DTS_SYNC);
    int headerWord = ((nblks & 0x7F) << 18) | ((fsize & 0x3FFF) << 4);
    bb.putInt(4, headerWord);
    return data;
  }

  /** Creates a synthetic DTS-HD extension substream frame with valid sync word and size header. */
  private static byte[] createDtsExtensionFrame(int size, boolean longHeader, byte fill) {
    byte[] data = new byte[size];
    Arrays.fill(data, fill);
    int nuExSSFsize = size - 1;
    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
    bb.putInt(0, DTS_EXT);
    long bits =
        longHeader
            ? (1L << 37) | ((nuExSSFsize & 0xFFFFFL) << 5)
            : ((nuExSSFsize & 0xFFFFL) << 13);
    for (int i = 0; i < 6; i++) {
      data[4 + i] = (byte) (bits >> (40 - 8 * i));
    }
    return data;
  }

  private static void assertChunkPtsProgression(
      RecordingAudioOutput recordingOutput, long basePtsUs, int frequency) {
    int bytesPerSecond = Iec61937Util.getBytesPerSecond(frequency);
    assertThat(recordingOutput.ptsUsList).hasSize(recordingOutput.chunks.size());
    long cumulativeBytes = 0;
    for (int i = 0; i < recordingOutput.chunks.size(); i++) {
      long expectedPtsUs =
          basePtsUs + Util.scaleLargeTimestamp(cumulativeBytes, C.MICROS_PER_SECOND, bytesPerSecond);
      assertThat(recordingOutput.ptsUsList.get(i)).isEqualTo(expectedPtsUs);
      cumulativeBytes += recordingOutput.chunks.get(i).length;
    }
  }

  private static byte[] concat(byte[]... arrays) {
    int total = 0;
    for (byte[] array : arrays) {
      total += array.length;
    }
    byte[] result = new byte[total];
    int offset = 0;
    for (byte[] array : arrays) {
      System.arraycopy(array, 0, result, offset, array.length);
      offset += array.length;
    }
    return result;
  }

  /** Minimal fake {@link AudioOutput} that records written chunks and simulates backpressure. */
  private static final class RecordingAudioOutput implements AudioOutput {

    final List<byte[]> chunks = new ArrayList<>();
    final List<Long> ptsUsList = new ArrayList<>();
    private final long bufferSizeInFrames;
    boolean acceptWrites = true;
    boolean stallAfterNextWrite = false;
    int flushCount;
    int stopCount;
    int releaseCount;

    RecordingAudioOutput() {
      this(/* bufferSizeInFrames= */ 4096);
    }

    RecordingAudioOutput(long bufferSizeInFrames) {
      this.bufferSizeInFrames = bufferSizeInFrames;
    }

    byte[] getAllWrittenBytes() {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      for (byte[] chunk : chunks) {
        out.write(chunk, 0, chunk.length);
      }
      return out.toByteArray();
    }

    @Override
    public void play() {}

    @Override
    public void pause() {}

    @Override
    public boolean write(
        @NonNull ByteBuffer buffer, int encodedAccessUnitCount, long presentationTimeUs) {
      if (!acceptWrites) {
        return false;
      }
      byte[] copy = new byte[buffer.remaining()];
      buffer.get(copy);
      chunks.add(copy);
      ptsUsList.add(presentationTimeUs);
      if (stallAfterNextWrite) {
        stallAfterNextWrite = false;
        acceptWrites = false;
      }
      return true;
    }

    @Override
    public void flush() {
      flushCount++;
    }

    @Override
    public void stop() {
      stopCount++;
    }

    @Override
    public void release() {
      releaseCount++;
    }

    @Override
    public void setVolume(float volume) {}

    @Override
    public boolean isOffloadedPlayback() {
      return false;
    }

    @Override
    public int getAudioSessionId() {
      return C.AUDIO_SESSION_ID_UNSET;
    }

    @Override
    public int getSampleRate() {
      return 192_000;
    }

    @Override
    public long getBufferSizeInFrames() {
      return bufferSizeInFrames;
    }

    @Override
    public long getPositionUs() {
      return 0;
    }

    @NonNull
    @Override
    public PlaybackParameters getPlaybackParameters() {
      return PlaybackParameters.DEFAULT;
    }

    @Override
    public boolean isStalled() {
      return false;
    }

    @Override
    public void addListener(@NonNull Listener listener) {}

    @Override
    public void removeListener(@NonNull Listener listener) {}

    @Override
    public void setPlaybackParameters(@NonNull PlaybackParameters playbackParams) {}

    @Override
    public void setOffloadDelayPadding(int delayInFrames, int paddingInFrames) {}

    @Override
    public void setOffloadEndOfStream() {}

    @Override
    public void attachAuxEffect(int effectId) {}

    @Override
    public void setAuxEffectSendLevel(float level) {}

    @Override
    public void setPreferredDevice(@Nullable AudioDeviceInfo preferredDevice) {}
  }
}
