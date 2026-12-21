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

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;

/**
 * Utility methods for IEC 61937 high-bitrate (8-channel, 16-bit) passthrough encapsulation.
 */
public class Iec61937Util {

  private static final short SYNC_WORD_1 = (short) 0xF872;
  private static final short SYNC_WORD_2 = 0x4E1F;

  /**
   * Builds an 8-byte IEC 61937 burst preamble ({@code Pa}, {@code Pb}, {@code Pc}, {@code Pd})
   * in big-endian byte order.
   *
   * @param type       The IEC 61937 {@code Pc} burst-info word (data type and data-type-dependent
   *                   info).
   * @param payloadLen The IEC 61937 {@code Pd} length field (in bytes or bits depending on data
   *                   type).
   * @return The 8-byte IEC 61937 preamble.
   */
  public static byte[] getIec61937Header(short type, short payloadLen) {
    byte[] buffer = new byte[8];
    ByteBuffer byteBuffer = ByteBuffer.wrap(buffer);
    byteBuffer.putShort(SYNC_WORD_1);
    byteBuffer.putShort(SYNC_WORD_2);
    byteBuffer.putShort(type);
    byteBuffer.putShort(payloadLen);
    return buffer;
  }

  /**
   * Returns the 8-channel IEC 61937 carrier sample rate in Hz for the given stream sample rate.
   *
   * @param sampleRate The encoded audio stream sample rate in Hz.
   * @return {@code 176_400} for multiples of 44,100 Hz, or {@code 192_000} otherwise.
   */
  public static int getIecSampleRate(int sampleRate) {
    return sampleRate % 44100 == 0 ? 176_400 : 192_000;
  }

  /**
   * Returns the byte rate (bytes per second) of an 8-channel, 16-bit IEC 61937 stream for the
   * given stream sample rate.
   *
   * @param sampleRate The encoded audio stream sample rate in Hz.
   * @return The IEC 61937 stream byte rate in bytes per second.
   */
  public static int getBytesPerSecond(int sampleRate) {
    return Iec61937Util.getIecSampleRate(sampleRate) * 8 * 2;
  }

  /**
   * Copies as many 16-bit shorts as will fit from {@code source} into {@code target}, relying on
   * {@link ShortBuffer#put(ShortBuffer)} to handle byte-order conversion.
   *
   * @param source The source buffer; its limit is preserved if only partially consumed.
   * @param target The destination buffer.
   * @return The number of payload bytes (twice the number of shorts) copied.
   */
  public static int append(ShortBuffer source, ShortBuffer target) {
    int sourceRemaining = source.remaining();
    int transferShorts = Math.min(sourceRemaining, target.remaining());
    if (sourceRemaining > transferShorts) {
      final int inLimit = source.limit();
      source.limit(source.position() + transferShorts);
      target.put(source);
      source.limit(inLimit);
    } else {
      target.put(source);
    }
    return transferShorts * 2;
  }

  /**
   * Creates a sliced view of {@code shortBuffer} starting at its current position with the given
   * length, leaving {@code shortBuffer}'s original limit unchanged.
   *
   * @param shortBuffer The buffer to slice.
   * @param len         The number of shorts in the returned slice.
   * @return A {@link ShortBuffer} slice of length {@code len}.
   */
  public static ShortBuffer slice(ShortBuffer shortBuffer, int len) {
    int inLimit = shortBuffer.limit();
    try {
      shortBuffer.limit(shortBuffer.position() + len);
      return shortBuffer.slice();
    } finally {
      shortBuffer.limit(inLimit);
    }
  }
}
