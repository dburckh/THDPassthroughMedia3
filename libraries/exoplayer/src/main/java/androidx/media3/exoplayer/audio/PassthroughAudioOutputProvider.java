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

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.UnstableApi;
import java.util.Objects;

/**
 * An {@link AudioOutputProvider} that plays Dolby TrueHD through a {@link TrueHdMatAudioOutput}
 * (as IEC 61937 MAT bursts) and DTS-HD through a {@link DtsHdAudioOutput} (as IEC 61937 Type IV
 * bursts), delegating all other formats to a wrapped {@link AudioOutputProvider}.
 *
 * <p>Tunneled playback is passed on to {@link TrueHdMatAudioOutput} and {@link DtsHdAudioOutput}.
 */
@UnstableApi
public final class PassthroughAudioOutputProvider extends ForwardingAudioOutputProvider {

  /**
   * Sentinel channel mask placed in {@link OutputConfig#channelMask} to indicate IEC 61937
   * passthrough; overridden with the real IEC 61937 channel mask in {@link TrueHdMatAudioOutput}
   * and {@link DtsHdAudioOutput}.
   */
  public static final int CHANNEL_MASK_IEC61937 = -1;

  @Nullable
  private final AudioManager audioManager;
  private Clock clock;

  /**
   * Creates an instance that delegates formats other than TrueHD and DTS-HD to an {@link
   * AudioTrackAudioOutputProvider}.
   *
   * @param context The {@link Context}.
   */
  public PassthroughAudioOutputProvider(Context context) {
    this(context, new AudioTrackAudioOutputProvider.Builder(context).build());
  }

  /**
   * Creates an instance.
   *
   * @param context The {@link Context}.
   * @param audioOutputProvider The {@link AudioOutputProvider} for formats other than TrueHD and
   *     DTS-HD.
   */
  public PassthroughAudioOutputProvider(Context context, AudioOutputProvider audioOutputProvider) {
    super(audioOutputProvider);
    audioManager =
        (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    clock = Clock.DEFAULT;
  }

  @Override
  public FormatSupport getFormatSupport(FormatConfig formatConfig) {
    int passthroughFormat = getPassthroughFormat(formatConfig.format);
    if (passthroughFormat != C.ENCODING_INVALID) {
      if (isIec61937Supported(passthroughFormat)) {
        return new FormatSupport.Builder().setFormatSupportLevel(FORMAT_SUPPORTED_DIRECTLY).build();
      }
    }
    return super.getFormatSupport(formatConfig);
  }

  @Override
  public OutputConfig getOutputConfig(FormatConfig formatConfig) throws ConfigurationException {
    int passthroughFormat = getPassthroughFormat(formatConfig.format);
    if (passthroughFormat != C.ENCODING_INVALID) {
      if (isIec61937Supported(passthroughFormat)) {
        return new OutputConfig.Builder()
            .setEncoding(passthroughFormat)
            .setSampleRate(formatConfig.format.sampleRate)
            .setChannelMask(CHANNEL_MASK_IEC61937)
            .setBufferSize(
                formatConfig.preferredBufferSize != C.LENGTH_UNSET
                    ? formatConfig.preferredBufferSize
                    // 125ms
                    : (Iec61937Util.getBytesPerSecond(formatConfig.format.sampleRate) / 8))
            .setAudioSessionId(formatConfig.audioSessionId)
            .setAudioAttributes(formatConfig.audioAttributes)
            .setVirtualDeviceId(formatConfig.virtualDeviceId)
            .setIsTunneling(formatConfig.enableTunneling)
            .setIsOffload(false)
            .setUsePlaybackParameters(false)
            .build();
      }
    }
    return super.getOutputConfig(formatConfig);
  }

  @Override
  public AudioOutput getAudioOutput(OutputConfig config) throws InitializationException {
    if (config.channelMask == CHANNEL_MASK_IEC61937) {
      if (config.encoding == C.ENCODING_DOLBY_TRUEHD) {
        return TrueHdMatAudioOutput.create(config, /* capabilityChangeListener= */ null, clock);
      } else if (config.encoding == C.ENCODING_DTS_HD) {
        return DtsHdAudioOutput.create(config, /* capabilityChangeListener= */ null, clock);
      }
    }
    return super.getAudioOutput(config);
  }

  @Override
  public void setClock(Clock clock) {
    this.clock = clock;
    super.setClock(clock);
  }

  private boolean isIec61937Supported(final int audioFormat) {
    if (audioManager != null) {
      AudioDeviceInfo[] infos = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
      if (infos != null) {
        for (AudioDeviceInfo info : infos) {
          boolean formatSupported = false;
          boolean iec61937 = false;
          for (int encoding : info.getEncodings()) {
            if (encoding == audioFormat) {
              formatSupported = true;
            } else if (encoding == AudioFormat.ENCODING_IEC61937) {
              iec61937 = true;
            }
          }
          if (formatSupported && iec61937) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static int getPassthroughFormat(Format format) {
    if (Objects.equals(format.sampleMimeType, MimeTypes.AUDIO_TRUEHD)) {
      return C.ENCODING_DOLBY_TRUEHD;
    } else if (Objects.equals(format.sampleMimeType, MimeTypes.AUDIO_DTS_HD)) {
      return C.ENCODING_DTS_HD;
    } else {
      return C.ENCODING_INVALID;
    }
  }
}
