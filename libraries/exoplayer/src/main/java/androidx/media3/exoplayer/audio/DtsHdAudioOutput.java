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


import static com.google.common.base.Preconditions.checkArgument;

import android.media.AudioFormat;
import android.media.AudioTrack;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.Util;
import androidx.media3.exoplayer.audio.AudioOutputProvider.InitializationException;
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig;
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput.CapabilityChangeListener;

import java.math.RoundingMode;
import java.nio.ByteBuffer;

public final class DtsHdAudioOutput extends ForwardingAudioOutput {
  private static final String TAG = "DtsHdAudioOutput";

  private static final int DTS_SYNC = 0x7FFE8001;
  private static final int DTS_EXT = 0x64582025;

  // Per the Android spec this has to be CHANNEL_OUT_STEREO, but the IEC61937 spec says
  // it has to be CHANNEL_OUT_7POINT1_SURROUND and the decoder hangs if it isn't.
  // https://developer.android.com/reference/android/media/AudioFormat#ENCODING_IEC61937
  private static final int IEC61937_CHANNEL_MASK = AudioFormat.CHANNEL_OUT_7POINT1_SURROUND;

  private static final int ACCESS_UNIT_NEW = -1;

  private static final int MIN_ACCESS_UNIT_SIZE = 8;

  // The size of a full DTS-HD packet at 512 sampleBlocks
  private static final int ZERO_BYTES = 32768;

  private static android.media.AudioAttributes getTunnelingAudioAttributes() {
    return new android.media.AudioAttributes.Builder()
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
        .setFlags(android.media.AudioAttributes.FLAG_HW_AV_SYNC)
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .build();
  }

  public static DtsHdAudioOutput create(
      OutputConfig dtsHdConfig,
      @Nullable CapabilityChangeListener capabilityChangeListener,
      Clock clock)
      throws InitializationException {
    checkArgument(dtsHdConfig.encoding == C.ENCODING_DTS_HD);
    int iecSampleRate = Iec61937Util.getIecSampleRate(dtsHdConfig.sampleRate);
    int bytesPerSecond = Iec61937Util.getBytesPerSecond(dtsHdConfig.sampleRate);
    int sampleBlockSize = bytesPerSecond * DtsPacket.MIN_SAMPLE_BLOCKS / dtsHdConfig.sampleRate;
    int minBufferSize = sampleBlockSize * 10;
    int bufferSize =
        Util.ceilDivide(Math.max(dtsHdConfig.bufferSize, minBufferSize), sampleBlockSize)
            * sampleBlockSize;

    AudioTrack audioTrack;
    try {
      audioTrack =
          new AudioTrack.Builder()
              .setAudioAttributes(
                  dtsHdConfig.isTunneling
                      ? getTunnelingAudioAttributes()
                      : dtsHdConfig.audioAttributes.getPlatformAudioAttributes())
              .setAudioFormat(
                  new AudioFormat.Builder()
                      .setEncoding(AudioFormat.ENCODING_IEC61937)
                      .setSampleRate(iecSampleRate)
                      .setChannelMask(IEC61937_CHANNEL_MASK)
                      .build())
              .setTransferMode(AudioTrack.MODE_STREAM)
              .setBufferSizeInBytes(bufferSize)
              .setSessionId(dtsHdConfig.audioSessionId)
              .build();
    } catch (UnsupportedOperationException | IllegalArgumentException e) {
      throw new InitializationException(e);
    }
    if (audioTrack.getState() != AudioTrack.STATE_INITIALIZED) {
      audioTrack.release();
      throw new InitializationException();
    }

    // The IEC 61937 stream is handled like 8 channel 16-bit PCM for writing and position tracking.
    OutputConfig iecConfig =
        dtsHdConfig
            .buildUpon()
            .setEncoding(C.ENCODING_PCM_16BIT)
            .setSampleRate(iecSampleRate)
            .setChannelMask(IEC61937_CHANNEL_MASK)
            .setBufferSize(bufferSize)
            .setIsOffload(false)
            .setUsePlaybackParameters(false)
            .setUseOffloadGapless(false)
            .build();
    AudioTrackAudioOutput iecOutput =
        new AudioTrackAudioOutput(
            audioTrack,
            iecConfig,
            capabilityChangeListener,
            /* maxPlaybackSpeed= */ 1f,
            clock);
    return new DtsHdAudioOutput(iecOutput, dtsHdConfig.sampleRate);
  }

  private final AudioOutput passthroughOutput;
  // DTS-HD stream frequency (48kHz)
  private final int frequency;

  private final ByteBuffer zeroBuffer = ByteBuffer.allocateDirect(ZERO_BYTES);
  private final DtsPacket dtsPacket = new DtsPacket();
  private final byte[] work = new byte[6];
  private final ParsableBitArray bitStream = new ParsableBitArray(work);
  private final int bytesPerSecond;

  private long basePtsUs = C.TIME_UNSET;
  private long bytesWritten = 0;
  // Remaining amount of padding to write
  private int dataBurstRemaining = 0;

  // The number of access unit bytes previously written to the DtsPacket
  // This allows us to recreate the access unit buffer across write()s.
  // ACCESS_UNIT_NEW is a special flag indicating this is the first time
  // we have encountered this access unit and we need to call processTiming().
  private int accessUnitWritten = ACCESS_UNIT_NEW;

  public DtsHdAudioOutput(AudioOutput audioOutput, int frequency) {
    super(audioOutput);
    passthroughOutput = audioOutput;
    this.frequency = frequency;
    bytesPerSecond = Iec61937Util.getBytesPerSecond(frequency);
    zeroBuffer.limit(zeroBuffer.position());
  }

  private boolean writePadding() throws WriteException {
    while (dataBurstRemaining > 0) {
      if (!zeroBuffer.hasRemaining()) {
        zeroBuffer.position(0);
        zeroBuffer.limit(Math.min(dataBurstRemaining, ZERO_BYTES));
      }
      if (passthroughOutput.write(zeroBuffer, 1, getPtsUs())) {
        bytesWritten += zeroBuffer.position();
        dataBurstRemaining -= zeroBuffer.position();
      } else {
        return false;
      }
    }
    return true;
  }

  private long getPtsUs() {
    if (basePtsUs == C.TIME_UNSET) {
      return C.TIME_UNSET;
    }
    return basePtsUs + Util.scaleLargeTimestamp(bytesWritten, C.MICROS_PER_SECOND, bytesPerSecond);
  }


  private boolean writeAccessUnit(ByteBuffer accessUnitBuffer) throws WriteException {
    ByteBuffer writeBuffer;
    while ((writeBuffer = dtsPacket.append(accessUnitBuffer)).hasRemaining()) {
      if (passthroughOutput.write(writeBuffer, 1, getPtsUs())) {
        bytesWritten += writeBuffer.position();
        dataBurstRemaining -= writeBuffer.position();
      } else {
        return false;
      }
    }
    return true;
  }

  /**
   * Limit the workBuffer to the size of the access until starting at position
   * @param workBuffer
   * @return
   */
  int limitToAccessUnit(ByteBuffer workBuffer) {
    final int pos = workBuffer.position();
    final int sampleBlocks;
    int size;
    try {
      final int remaining = workBuffer.remaining();
      if (remaining < MIN_ACCESS_UNIT_SIZE) {
        return -1;
      }
      if (workBuffer.getInt() == DTS_SYNC) {
        workBuffer.get(work, 0, 4);
        bitStream.reset(work, 4);
        bitStream.skipBits(1 + 5 + 1); // FTYPE + SHORT + CPF
        sampleBlocks = (bitStream.readBits(7) + 1) * 32; // 512
        size = bitStream.readBits(14) + 1;
      } else {
        return -10;
      }
      // Check for extension(s)
      // There may be another extension, but have faith in our muxer/demux if the size == remaining
      while (size != remaining) {
        if (size + 10 > remaining) {
          return -2;
        }
        workBuffer.position(pos + size);
        int nextSync = workBuffer.getInt();
        if (nextSync == DTS_EXT) {
          int nuExSSFsize = getNuExSSFsize(workBuffer);
          size += nuExSSFsize + 1;
          if (remaining < size) {
            return -3;
          }
        } else {
          if (nextSync != DTS_SYNC) {
            return -11;
          }
          break;
        }
      }
    } finally {
      workBuffer.position(pos);
    }
    workBuffer.limit(pos + size);
    return sampleBlocks;
  }

  @Override
  public boolean write(ByteBuffer buffer, int encodedAccessUnitCount, long presentationTimeUs) throws WriteException {
    if (basePtsUs == C.TIME_UNSET) {
      basePtsUs = presentationTimeUs;
    }
    ByteBuffer workBuffer = buffer.duplicate();
    final int limit = buffer.limit();
    ByteBuffer accessUnit;
    do {
      workBuffer.position(buffer.position());
      int sampleBlocks = limitToAccessUnit(workBuffer);
      if (sampleBlocks < 0) {
        String message;
        switch (sampleBlocks) {
          case -1:
            message = "DTS buffer underrun";
            break;
          case -2:
          case -3:
            message = "DTS EXT buffer underrun";
            break;
          case -10:
          case -11:
            message = "Expected DTS SYNC";
            break;
          default:
            throw new RuntimeException("Unknown Error");
        }
        Log.d(TAG, message);
        buffer.position(buffer.limit());
        accessUnitWritten = -1;
        return true;
      }
      accessUnit = workBuffer.slice();
      if (accessUnitWritten == ACCESS_UNIT_NEW) {
        dataBurstRemaining = bytesPerSecond / frequency * sampleBlocks;
        dtsPacket.init(accessUnit.capacity(), dataBurstRemaining);
      } else {
        accessUnit.position(accessUnitWritten);
      }
      if (writeAccessUnit(accessUnit) && writePadding()) {
        // Access unit written to DtsPacket.
        buffer.position(buffer.position() + accessUnit.capacity());
        accessUnitWritten = ACCESS_UNIT_NEW;
      } else {
        accessUnitWritten = accessUnit.position();
        break;
      }
      workBuffer.limit(limit);
    } while (buffer.hasRemaining());
    return !buffer.hasRemaining();
  }

  private int getNuExSSFsize(ByteBuffer workBuffer) {
    workBuffer.get(work);
    bitStream.reset(work, 6);
    bitStream.skipBits(10); // UserDefinedBits (8) + nExtSSIndex (2)
    int nuBits4ExSSFsizeBits;
    int nuExSSFsizeBits;
    if (bitStream.readBits(1) == 0) {
      nuBits4ExSSFsizeBits = 8;
      nuExSSFsizeBits = 16;
    } else {
      nuBits4ExSSFsizeBits = 12;
      nuExSSFsizeBits = 20;
    }
    bitStream.skipBits(nuBits4ExSSFsizeBits);
    return bitStream.readBits(nuExSSFsizeBits);
  }

  /**
   * Reset the state information to its initial value.
   */
  private void resetState() {
    dtsPacket.reset();
    zeroBuffer.limit(zeroBuffer.position());
    accessUnitWritten = ACCESS_UNIT_NEW;
    dataBurstRemaining = 0;
    bytesWritten = 0;
    basePtsUs = C.TIME_UNSET;
  }

  @Override
  public void flush() {
    resetState();
    super.flush();
  }

  @Override
  public void stop() {
    try {
      ByteBuffer buffer = dtsPacket.getByteBuffer();
      if (buffer.hasRemaining()) {
        passthroughOutput.write(buffer, 1, getPtsUs());
      }
    } catch (WriteException e) {
      Log.w(TAG, "Failed to write DtsPacket", e);
    } finally {
      resetState();
    }
    super.stop();
  }

  @Override
  public void release() {
    dtsPacket.reset();
    super.release();
  }

  @Override
  public int getSampleRate() {
    return frequency;
  }
  @Override
  public long getBufferSizeInFrames() {
    return Util.scaleLargeValue(
        super.getBufferSizeInFrames(), frequency,
        Iec61937Util.getIecSampleRate(frequency), RoundingMode.DOWN);
  }
}
