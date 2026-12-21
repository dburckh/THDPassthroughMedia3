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

import static com.google.common.truth.Truth.assertThat;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Unit tests for {@link Iec61937Util}. */
@RunWith(AndroidJUnit4.class)
public final class Iec61937UtilTest {

  @Test
  public void getIec61937Header_returnsExpectedHeaderBytes() {
    byte[] trueHdHeader =
        Iec61937Util.getIec61937Header(
            TrueHdMatAudioOutput.TYPE_TRUEHD, (short) MatPacket.MAT_PACKET_SIZE);
    assertThat(trueHdHeader)
        .isEqualTo(
            new byte[] {
              (byte) 0xF8, 0x72, 0x4E, 0x1F, 0x00, 0x16, (byte) 0xEF, (byte) 0xF0
            });

    byte[] dtsHdHeader = Iec61937Util.getIec61937Header((short) 0x0411, (short) 0x1234);
    assertThat(dtsHdHeader)
        .isEqualTo(
            new byte[] {
              (byte) 0xF8, 0x72, 0x4E, 0x1F, 0x04, 0x11, 0x12, 0x34
            });
  }

  @Test
  public void getIecSampleRate_returnsExpectedSampleRate() {
    assertThat(Iec61937Util.getIecSampleRate(48_000)).isEqualTo(192_000);
    assertThat(Iec61937Util.getIecSampleRate(96_000)).isEqualTo(192_000);
    assertThat(Iec61937Util.getIecSampleRate(192_000)).isEqualTo(192_000);
    assertThat(Iec61937Util.getIecSampleRate(44_100)).isEqualTo(176_400);
    assertThat(Iec61937Util.getIecSampleRate(88_200)).isEqualTo(176_400);
    assertThat(Iec61937Util.getIecSampleRate(176_400)).isEqualTo(176_400);
  }

  @Test
  public void getBytesPerSecond_returnsEightChannel16BitIecRate() {
    assertThat(Iec61937Util.getBytesPerSecond(48_000)).isEqualTo(192_000 * 8 * 2);
    assertThat(Iec61937Util.getBytesPerSecond(96_000)).isEqualTo(192_000 * 8 * 2);
    assertThat(Iec61937Util.getBytesPerSecond(44_100)).isEqualTo(176_400 * 8 * 2);
    assertThat(Iec61937Util.getBytesPerSecond(88_200)).isEqualTo(176_400 * 8 * 2);
  }

  @Test
  public void append_sourceFitsInTarget_copiesAllShortsWithByteOrderConversion() {
    ByteBuffer sourceBytes =
        ByteBuffer.wrap(new byte[] {0x12, 0x34, 0x56, 0x78, (byte) 0x9A, (byte) 0xBC})
            .order(ByteOrder.BIG_ENDIAN);
    ShortBuffer source = sourceBytes.asShortBuffer();
    ByteBuffer targetBytes = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN);
    ShortBuffer target = targetBytes.asShortBuffer();

    int bytesCopied = Iec61937Util.append(source, target);

    assertThat(bytesCopied).isEqualTo(6);
    assertThat(source.hasRemaining()).isFalse();
    assertThat(target.position()).isEqualTo(3);
    assertThat(targetBytes.array())
        .isEqualTo(new byte[] {0x34, 0x12, 0x78, 0x56, (byte) 0xBC, (byte) 0x9A, 0, 0, 0, 0});
  }

  @Test
  public void append_sourceLargerThanTarget_fillsTargetAndRestoresSourceLimit() {
    ShortBuffer source = ShortBuffer.wrap(new short[] {10, 20, 30, 40, 50});
    ShortBuffer target = ShortBuffer.allocate(3);

    int bytesCopied = Iec61937Util.append(source, target);

    assertThat(bytesCopied).isEqualTo(6);
    assertThat(source.position()).isEqualTo(3);
    assertThat(source.limit()).isEqualTo(5);
    assertThat(source.remaining()).isEqualTo(2);
    assertThat(target.hasRemaining()).isFalse();
    assertThat(target.array()).isEqualTo(new short[] {10, 20, 30});
  }

  @Test
  public void append_emptySourceOrFullTarget_returnsZeroAndLeavesBuffersUnchanged() {
    ShortBuffer emptySource = ShortBuffer.allocate(0);
    ShortBuffer target = ShortBuffer.allocate(4);

    assertThat(Iec61937Util.append(emptySource, target)).isEqualTo(0);
    assertThat(target.position()).isEqualTo(0);

    ShortBuffer nonEmptySource = ShortBuffer.wrap(new short[] {1, 2});
    target.position(target.limit());

    assertThat(Iec61937Util.append(nonEmptySource, target)).isEqualTo(0);
    assertThat(nonEmptySource.position()).isEqualTo(0);
  }

  @Test
  public void slice_slicesFromCurrentPositionAndPreservesOriginalLimit() {
    ShortBuffer source = ShortBuffer.allocate(20);
    for (short i = 0; i < 20; i++) {
      source.put(i, i);
    }
    source.position(4);
    source.limit(15);

    ShortBuffer sliced = Iec61937Util.slice(source, 5);

    assertThat(source.position()).isEqualTo(4);
    assertThat(source.limit()).isEqualTo(15);
    assertThat(sliced.capacity()).isEqualTo(5);
    assertThat(sliced.remaining()).isEqualTo(5);
    for (int i = 0; i < 5; i++) {
      assertThat(sliced.get(i)).isEqualTo((short) (4 + i));
    }
  }
}
