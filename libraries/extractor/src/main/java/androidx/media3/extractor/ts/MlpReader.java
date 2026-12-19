/*
 * Copyright (C) 2016 The Android Open Source Project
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
package androidx.media3.extractor.ts;

import static androidx.media3.common.util.Assertions.checkArgument;
import static androidx.media3.common.util.Assertions.checkState;
import static java.lang.Math.min;
import static java.lang.annotation.ElementType.TYPE_USE;

import android.util.Log;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Assertions;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.Ac3Util;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.TrueHdSampleRechunker;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;

import org.checkerframework.checker.nullness.qual.MonotonicNonNull;
import org.checkerframework.checker.nullness.qual.RequiresNonNull;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Parses an MLP / Dolby TrueHD elementary stream (DVD-Audio {@code 0xBB} and Blu-ray {@code 0xBA})
 * and extracts individual access units.
 *
 * <p>On Blu-ray discs ({@code stream_type = 0x83}), a lossless TrueHD stream is interleaved on the
 * same PID with an independent legacy AC-3 core ({@code 0x0B77}) for backwards compatibility with
 * receivers or TVs that cannot decode or passthrough TrueHD. This reader demuxes the two
 * substreams cleanly into separate {@link TrackOutput} instances:
 *
 * <ul>
 *   <li>Primary {@link TrackOutput}: Pure {@link MimeTypes#AUDIO_TRUEHD} (or {@link
 *       MimeTypes#AUDIO_MLP}) access units, rechunked in full {@link
 *       Ac3Util#TRUEHD_RECHUNK_SAMPLE_COUNT} (16) access-unit blocks via {@link
 *       TrueHdSampleRechunker} so HDMI passthrough and software decoders receive strictly aligned
 *       chunks without timestamp discontinuities.
 *   <li>Secondary {@link Ac3Reader}: Pure {@link MimeTypes#AUDIO_AC3} core frames routed to its
 *       own {@link TrackOutput} via exact frame-length slicing so {@link Ac3Reader} never consumes
 *       adjacent TrueHD bytes.
 * </ul>
 */
@UnstableApi
public final class MlpReader implements ElementaryStreamReader {

  private final String TAG = "MlpReader";

  /** Parsed metadata from an MLP or Dolby TrueHD Major Sync header. */
  public static final class MajorSyncInfo {

    /**
     * MLP stream types.
     */
    @Documented
    @Retention(RetentionPolicy.SOURCE)
    @Target(TYPE_USE)
    @IntDef({STREAM_TYPE_UNDEFINED, STREAM_TYPE_TRUEHD, STREAM_TYPE_MLP})
    public @interface StreamType {}

    /** Undefined stream type. */
    public static final int STREAM_TYPE_UNDEFINED = -1;

    /** Dolby TrueHD stream type (Blu-ray / UHD Blu-ray). */
    public static final int STREAM_TYPE_TRUEHD = 0xBA;

    /** Meridian Lossless Packing stream type (DVD-Audio). */
    public static final int STREAM_TYPE_MLP = 0xBB;

    /** Sample MIME type ({@link MimeTypes#AUDIO_TRUEHD} or {@link MimeTypes#AUDIO_MLP}). */
    @Nullable public final String mimeType;

    /** Whether the stream signals 16-channel presentation (Dolby Atmos object/bed extension). */
    boolean sixteenChannels;

    /**
     * The type of the stream if {@link #mimeType} is {@link MimeTypes#AUDIO_TRUEHD} or {@link
     * MimeTypes#AUDIO_MLP}, or {@link #STREAM_TYPE_UNDEFINED} otherwise.
     */
    public final @MajorSyncInfo.StreamType int streamType;

    /** The audio sampling rate in Hz. */
    public final int sampleRate;

    /** The number of audio channels. */
    public final int channelCount;

    /** The size of the access unit frame in bytes. */
    public final int frameSize;

    /** Number of PCM audio samples decoded from a single access unit (e.g., 40 at 48 kHz). */
    public final int sampleCount;

    /** The peak bitrate of audio samples in bits per second. */
    public final int peakBitrate;

    /** Number of substreams. Dolby Atmos typically carries 4 substreams. */
    public final int substreams;

    private MajorSyncInfo(
        @Nullable String mimeType,
        boolean sixteenChannels,
        @MajorSyncInfo.StreamType int streamType,
        int channelCount,
        int sampleRate,
        int frameSize,
        int sampleCount,
        int peakBitrate,
        int substreams) {
      this.mimeType = mimeType;
      this.sixteenChannels = sixteenChannels;
      this.streamType = streamType;
      this.channelCount = channelCount;
      this.sampleRate = sampleRate;
      this.frameSize = frameSize;
      this.sampleCount = sampleCount;
      this.peakBitrate = peakBitrate;
      this.substreams = substreams;
    }
  }

  private final Ac3Reader ac3Reader;
  // Groups access units into major-sync-aligned chunks expected by downstream decoders.
  private final TrueHdSampleRechunker trueHdSampleRechunker;

  /*
  Dolby TrueHD (MLP) high-level bitstream description.pdf
   */

  /*
  mlp_sync
    check_nibble v(4)
    access_unit_length u(12)
    input_timing u(16)
 */
  /** Size in bytes of the common MLP/TrueHD access unit prefix (length + input_timing). */
  private static final int MLP_SYNC_SIZE = 4;

  /*
  major_sync_info() {
    format_sync v(32) // 4 bytes from beginning
    format_info v(32) // + 4 = 8 bytes from beginning
    signature v(16) // + 2 = 10 bytes from beginning
    flags v(16) // + 2 = 12 bytes from beginning
    reserved v(16) // + 2 = 14 bytes from beginning
    variable_rate b(1)
    peak_data_rate u(15) // + 2 = 16 bytes from beginning
    substreams u(4)
    reserved v(2)
    extended_substream_info u(2) // + 1 = 17 bytes from beginning
    substream_info v(8) // + 1 = 18 bytes from beginning
    channel_meaning()
    major_sync_info_CRC u(16) // 2 bytes CRC
  }
  channel_meaning() {
    reserved v(6)
    2ch_control_enabled b(1)
    6ch_control_enabled b(1)
    8ch_control_enabled b(1)
    reserved v(1)
    drc_start_up_gain s(7)
    2ch_dialogue_norm u(6)
    2ch_mix_level u(6)
    6ch_dialogue_norm u(5)
    6ch_mix_level u(6)
    6ch_source_format v(5)
    8ch_dialogue_norm u(5)
    8ch_mix_level u(6)
    8ch_source_format v(6)
    reserved v(1)
    extra_channel_meaning_present b(1) // 8 bytes from beginning of channel_meaning
    if (extra_channel_meaning_present) {
      extra_channel_meaning_length u(4)
      extra_channel_meaning_data()
      padding pad(0…15)
    }
  }
  extra_channel_meaning_data() {
    if substream_info & 0x80 {
      16ch_channel_meaning()
      reserved v(((extra_channel_meaning_length+1)*16) - (16ch_channel_meaning_length_in_bits) - 4)
    }
    else {
      reserved v(((extra_channel_meaning_length+1)*16) - 4)
    }
 */
  /** Minimum size in bytes of the Major Sync payload following {@link #MLP_SYNC_SIZE}. */
  private static final int MAJOR_SYNC_INFO_SIZE_BASIC = 18 + 8 + 2;
  // MLP_SYNC_SIZE + MAJOR_SYNC_INFO_SIZE_BASIC is the minimum bytes to read to calc sync info size
  // since the header might cross over consume(), so combine all together into scratchBytes
  private static final int MAJOR_SYNC_SIZE_BASIC = MLP_SYNC_SIZE + MAJOR_SYNC_INFO_SIZE_BASIC;

  /** Upper 24 bits of the 32-bit Major Sync word ({@code 0xF8726F}). */
  private static final int SYNC_MAJOR = 0xF8726F;

  /** 16-bit syncword identifying an interleaved legacy AC-3 core frame. */
  public static final int SYNC_WORD_AC3 = 0x0B77;

  /** 32-bit Major Sync signature for Dolby TrueHD ({@code 0xF8726FBA}). */
  public static final int SYNC_DWORD_TRUEHD = 0xF8726FBA;

  /** 32-bit Major Sync signature for DVD-Audio MLP ({@code 0xF8726FBB}). */
  public static final int SYNC_DWORD_MLP = 0xF8726FBB;

  /** Byte length of {@link #SYNC_DWORD_TRUEHD} / {@link #SYNC_DWORD_MLP}. */
  public static final int SYNC_DWORD_TRUEHD_LEN = 4;

  // Minimum bytes required by Ac3Util.parseAc3SyncframeSize() to determine an AC-3 frame's length.
  private static final int AC3_HEADER_SIZE = 7;

  /** Maximum possible byte length of a single TrueHD/MLP access unit (12-bit word count * 2). */
  private static final int MAX_TRUEHD_FRAME_SIZE = 8192;

  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(TYPE_USE)
  @IntDef({
      STATE_SEEKING_MAJOR_SYNC,
      STATE_READING_FRAME_PREFIX,
      STATE_READING_TRUEHD_FRAME,
      STATE_READING_AC3_HEADER,
      STATE_FORWARDING_AC3_BODY
  })
  private @interface State {}

  /** Initial / resync state: scanning byte-by-byte until a valid 32-bit Major Sync is aligned. */
  private static final int STATE_SEEKING_MAJOR_SYNC = 0;

  /** Locked state: reading the first 2 bytes of the next frame to distinguish AC-3 vs TrueHD. */
  private static final int STATE_READING_FRAME_PREFIX = 1;

  /** Accumulating the remaining bytes of a TrueHD/MLP access unit into {@link #packetBuffer}. */
  private static final int STATE_READING_TRUEHD_FRAME = 2;

  /** Accumulating the 7-byte header of an interleaved AC-3 frame to determine its exact size. */
  private static final int STATE_READING_AC3_HEADER = 3;

  /** Forwarding the remaining body bytes of an AC-3 frame to {@link #ac3Reader}. */
  private static final int STATE_FORWARDING_AC3_BODY = 4;

  private final ParsableByteArray packetBuffer;
  private final ParsableByteArray ac3SliceBuffer;
  private final ParsableBitArray headerScratchBits;
  @Nullable
  private final String language;

  private @MonotonicNonNull String formatId;
  private @MonotonicNonNull TrackOutput output;

  private @State int state;
  private int bytesRead;
  private int targetFrameSize;
  private int ac3BodyBytesRemaining;
  private int syncSearchShiftRegister;

  // for parsing the header.
  private @MonotonicNonNull Format format;
  @Nullable private MajorSyncInfo majorSyncInfo;
  private int substreams;

  private long timeUsFromPes;
  private long currentFrameTimeUs;
  private boolean nextFrameIsKeyFrame;

  /**
   * Constructs a new reader for MLP / TrueHD (+ interleaved AC-3) elementary streams.
   *
   * @param language Track language.
   */
  public MlpReader(@Nullable String language) {
    this.language = language;
    headerScratchBits = new ParsableBitArray(new byte[MAJOR_SYNC_SIZE_BASIC]);
    packetBuffer = new ParsableByteArray(new byte[MAX_TRUEHD_FRAME_SIZE], 0);
    ac3SliceBuffer = new ParsableByteArray();
    trueHdSampleRechunker = new TrueHdSampleRechunker();
    ac3Reader = new Ac3Reader(language != null ? (language + "\n" + "(TrueHD Core)") : null);
    state = STATE_SEEKING_MAJOR_SYNC;
    timeUsFromPes = C.TIME_UNSET;
    currentFrameTimeUs = C.TIME_UNSET;
  }

  @Override
  public void seek() {
    majorSyncInfo = null;
    state = STATE_SEEKING_MAJOR_SYNC;
    bytesRead = 0;
    targetFrameSize = 0;
    ac3BodyBytesRemaining = 0;
    syncSearchShiftRegister = 0;
    substreams = 0;
    timeUsFromPes = C.TIME_UNSET;
    currentFrameTimeUs = C.TIME_UNSET;
    nextFrameIsKeyFrame = false;
    packetBuffer.reset(packetBuffer.getData(), 0);
    trueHdSampleRechunker.reset();
    ac3Reader.seek();
  }

  @Override
  public void createTracks(ExtractorOutput extractorOutput, TrackIdGenerator idGenerator) {
    // Primary lossless track (TrueHD or DVD-Audio MLP).
    idGenerator.generateNewId();
    formatId = idGenerator.getFormatId();
    output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);

    // Secondary legacy AC-3 core track on its own TrackIdGenerator ID and TrackOutput.
    ac3Reader.createTracks(extractorOutput, idGenerator);
  }

  /** Overrides the primary TrueHD/MLP {@link TrackOutput} (used when wrapping outputs). */
  public void setTrackOutput(TrackOutput trackOutput) {
    this.output = trackOutput;
  }

  @Override
  public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
    if (pesTimeUs != C.TIME_UNSET) {
      timeUsFromPes = pesTimeUs;
    }
  }

  @Override
  public void consume(ParsableByteArray pesBuffer) {
    Assertions.checkStateNotNull(output); // Asserts that createTracks has been called.

    while (pesBuffer.bytesLeft() > 0) {
      switch (state) {
        case STATE_SEEKING_MAJOR_SYNC:
          // Scan until an 8-byte window ends with 0xF8726FBA (TrueHD) or 0xF8726FBB (MLP).
          if (seekInitialMajorSync(pesBuffer)) {
            byte[] buf = packetBuffer.getData();
            int frameBytes = toUInt16((byte) (buf[0] & 0x0F), buf[1]) * 2;
            if (frameBytes < MLP_SYNC_SIZE + MAJOR_SYNC_INFO_SIZE_BASIC
                || frameBytes > MAX_TRUEHD_FRAME_SIZE) {
              // False sync signature; reset window and continue scanning.
              bytesRead = 0;
              syncSearchShiftRegister = 0;
            } else {
              latchNewFrameStartTime();
              targetFrameSize = frameBytes;
              state = STATE_READING_TRUEHD_FRAME;
            }
          }
          break;

        case STATE_READING_FRAME_PREFIX:
          // Read the first 2 bytes of the next frame to classify it as AC-3 or TrueHD/MLP.
          if (readBytesIntoPacketBuffer(pesBuffer, 2)) {
            byte[] buf = packetBuffer.getData();
            if (isAc3SyncWord(buf, 0, 2)) {
              // Forward the AC-3 PES packet's PTS strictly to ac3Reader when an AC-3 frame starts,
              // and clear timeUsFromPes so it cannot leak into a following TrueHD frame.
              ac3Reader.packetStarted(timeUsFromPes, /* flags= */ 0);
              timeUsFromPes = C.TIME_UNSET;
              targetFrameSize = AC3_HEADER_SIZE;
              state = STATE_READING_AC3_HEADER;
            } else {
              // TrueHD/MLP access units start with a 4-bit nibble + 12-bit word count (* 2 bytes).
              int frameBytes = toUInt16((byte) (buf[0] & 0x0F), buf[1]) * 2;
              if (frameBytes < 8 || frameBytes > MAX_TRUEHD_FRAME_SIZE) {
                // Invalid access unit length; drop lock and re-seek a Major Sync.
                bytesRead = 0;
                syncSearchShiftRegister = 0;
                state = STATE_SEEKING_MAJOR_SYNC;
              } else {
                latchNewFrameStartTime();
                targetFrameSize = frameBytes;
                state = STATE_READING_TRUEHD_FRAME;
              }
            }
          }
          break;

        case STATE_READING_AC3_HEADER:
          // Buffer the 7-byte AC-3 header so we can compute the exact AC-3 frame size.
          if (readBytesIntoPacketBuffer(pesBuffer, targetFrameSize)) {
            int ac3FrameSize = Ac3Util.parseAc3SyncframeSize(packetBuffer.getData());
            if (ac3FrameSize <= AC3_HEADER_SIZE) {
              // Invalid AC-3 header; re-seek a Major Sync.
              bytesRead = 0;
              syncSearchShiftRegister = 0;
              state = STATE_SEEKING_MAJOR_SYNC;
            } else {
              // Feed the 7-byte header to ac3Reader, then stream only the remaining body bytes.
              packetBuffer.setPosition(0);
              packetBuffer.setLimit(AC3_HEADER_SIZE);
              ac3Reader.consume(packetBuffer);

              ac3BodyBytesRemaining = ac3FrameSize - AC3_HEADER_SIZE;
              bytesRead = 0;
              state = STATE_FORWARDING_AC3_BODY;
            }
          }
          break;

        case STATE_FORWARDING_AC3_BODY:
          // Slice pesBuffer to exact AC-3 frame boundaries so Ac3Reader never over-reads into
          // the following TrueHD access unit.
          int chunkBytes = min(pesBuffer.bytesLeft(), ac3BodyBytesRemaining);
          int startPos = pesBuffer.getPosition();
          ac3SliceBuffer.reset(pesBuffer.getData(), startPos + chunkBytes);
          ac3SliceBuffer.setPosition(startPos);
          ac3Reader.consume(ac3SliceBuffer);
          pesBuffer.skipBytes(chunkBytes);
          ac3BodyBytesRemaining -= chunkBytes;
          if (ac3BodyBytesRemaining == 0) {
            state = STATE_READING_FRAME_PREFIX;
          }
          break;

        case STATE_READING_TRUEHD_FRAME:
          // Accumulate the complete TrueHD/MLP access unit across PES packet boundaries.
          if (readBytesIntoPacketBuffer(pesBuffer, targetFrameSize)) {
            boolean ok = processCompleteMlpFrame(packetBuffer.getData(), targetFrameSize);
            bytesRead = 0;
            if (ok) {
              state = STATE_READING_FRAME_PREFIX;
            } else {
              syncSearchShiftRegister = 0;
              state = STATE_SEEKING_MAJOR_SYNC;
            }
          }
          break;

        default:
          throw new IllegalStateException();
      }
    }
  }

  @Override
  public void packetFinished(boolean isEndOfInput) {
    if (isEndOfInput && output != null) {
      // Flush any remaining rechunked MLP/TrueHD access units at the end of the stream.
      trueHdSampleRechunker.outputPendingSampleMetadata(output, null);
    }
    ac3Reader.packetFinished(isEndOfInput);
  }

  /**
   * Consumes any pending PES timestamp when a TrueHD/MLP frame starts, updating {@link
   * #currentFrameTimeUs} whenever a new PES packet provides a valid timestamp.
   */
  private void latchNewFrameStartTime() {
    if (timeUsFromPes != C.TIME_UNSET) {
      currentFrameTimeUs = timeUsFromPes;
      timeUsFromPes = C.TIME_UNSET;
    }
  }

  /**
   * Slides an 8-byte window through {@code data} until bytes {@code [4..7]} match {@link
   * #SYNC_DWORD_TRUEHD} or {@link #SYNC_DWORD_MLP}, leaving the 8-byte prefix in {@link
   * #packetBuffer}.
   */
  private boolean seekInitialMajorSync(ParsableByteArray data) {
    byte[] buf = packetBuffer.getData();
    while (data.bytesLeft() > 0) {
      int b = data.readUnsignedByte();
      if (bytesRead < 8) {
        buf[bytesRead++] = (byte) b;
      } else {
        System.arraycopy(buf, 1, buf, 0, 7);
        buf[7] = (byte) b;
      }
      syncSearchShiftRegister = (syncSearchShiftRegister << 8) | b;
      if (bytesRead == 8 && isMlpOrTrueHDSyncDWord(syncSearchShiftRegister)) {
        return true;
      }
    }
    return false;
  }

  /** Appends bytes from {@code source} into {@link #packetBuffer} until {@code targetLength}. */
  private boolean readBytesIntoPacketBuffer(ParsableByteArray source, int targetLength) {
    int toCopy = min(source.bytesLeft(), targetLength - bytesRead);
    if (toCopy > 0) {
      source.readBytes(packetBuffer.getData(), bytesRead, toCopy);
      bytesRead += toCopy;
    }
    return bytesRead == targetLength;
  }

  /**
   * Validates and emits a complete TrueHD/MLP access unit stored in {@code frameData[0..frameSize)}.
   *
   * @return {@code true} if the frame is valid and stream sync is maintained; {@code false} if
   *     checksum or parity validation failed and sync must be re-acquired.
   */
  private boolean processCompleteMlpFrame(byte[] frameData, int frameSize) {
    boolean isMajorSync = detectMlpMajorSyncWord(frameData, 0, frameSize) > 0;

    if (isMajorSync) {
      MajorSyncInfo parsedInfo = parseMlpMajorSyncInfo(frameData, frameSize);
      if (parsedInfo == null) {
        return false;
      }
      majorSyncInfo = parsedInfo;
      applyMajorSyncInfo(parsedInfo);

      // Do NOT flush trueHdSampleRechunker before Major Syncs: DefaultAudioSink assumes every
      // passthrough TrueHD buffer contains Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT (16) access units.
      nextFrameIsKeyFrame = true;
      trueHdSampleRechunker.setFoundSyncframe(true);
    } else {
      if (majorSyncInfo == null || !validateMinorSyncParity(frameData, frameSize, substreams)) {
        return false;
      }
    }

    if (currentFrameTimeUs == C.TIME_UNSET) {
      return true;
    }

    packetBuffer.setPosition(0);
    packetBuffer.setLimit(frameSize);
    output.sampleData(packetBuffer, frameSize);

    int bufferFlags = nextFrameIsKeyFrame ? C.BUFFER_FLAG_KEY_FRAME : 0;
    nextFrameIsKeyFrame = false;

    trueHdSampleRechunker.sampleMetadata(
        output, currentFrameTimeUs, bufferFlags, frameSize, /* offset= */ 0, /* cryptoData= */ null);

    return true;
  }

  /** Updates cached substream state and emits the {@link Format} if changed. */
  private void applyMajorSyncInfo(MajorSyncInfo info) {
    this.substreams = info.substreams;

    if (format == null
        || info.channelCount != format.channelCount
        || info.sampleRate != format.sampleRate
        || !Util.areEqual(info.mimeType, format.sampleMimeType)) {
      String label = info.sixteenChannels && info.substreams >= 4 ? "Dolby Atmos" : null;
      Format.Builder formatBuilder =
          new Format.Builder()
              .setId(formatId)
              .setSampleMimeType(info.mimeType)
              .setChannelCount(info.channelCount)
              .setSampleRate(info.sampleRate)
              .setLanguage(language)
              .setLabel(label)
              .setPeakBitrate(info.peakBitrate);
      if (MimeTypes.AUDIO_TRUEHD.equals(info.mimeType)) {
        formatBuilder.setAverageBitrate(info.peakBitrate);
      }
      format = formatBuilder.build();
      output.format(format);
    }
  }

  /**
   * Checks whether {@code buffer[offset + 4 .. offset + 7]} matches a TrueHD or MLP Major Sync
   * signature.
   *
   * @return {@code 1} if a Major Sync word is present, {@code 0} if not, or {@code -1} if fewer
   *     than 8 bytes are available.
   */
  private static int detectMlpMajorSyncWord(
      @NonNull byte[] buffer, int offset, int bufferLimit) {
    if (bufferLimit - offset >= MLP_SYNC_SIZE + SYNC_DWORD_TRUEHD_LEN) {
      long prefixedSyncBytes = toUInt64BE(buffer, offset);
      return isMlpOrTrueHDSyncDWord((int) prefixedSyncBytes) ? 1 : 0;
    }
    return -1;
  }

  /**
   * Verifies the 4-bit XOR header parity of an MLP/TrueHD minor sync access unit across all
   * substream directory entries.
   */
  private static boolean validateMinorSyncParity(byte[] buf, int limit, int substreams) {
    int p = 0;
    byte parityBits = 0;
    for (int i = -1; i < substreams; i++) {
      if (p + 2 > limit) {
        return false;
      }
      parityBits ^= buf[p++];
      parityBits ^= buf[p++];
      if (i < 0 || (buf[p - 2] & 0x80) != 0) {
        if (p + 2 > limit) {
          return false;
        }
        parityBits ^= buf[p++];
        parityBits ^= buf[p++];
      }
    }
    int v = parityBits & 0xFF;
    return (((v >> 4) ^ v) & 0x0F) == 0x0F;
  }

  private static final int CRC_TABLE_SIZE = 257;
  @Nullable private static final int[] crc2D = crcInit(0, 16, 0x002D, CRC_TABLE_SIZE);

  public static int swap16(int x) {
    return ((x << 8) & 0xff00) | ((x >> 8) & 0x00ff);
  }

  public static int swap32(int x) {
    return (swap16(x) << 16) | (swap16(x >>> 16));
  }

  /**
   * Initializes a CRC lookup table (ported from FFmpeg {@code av_crc_init}).
   *
   * @param le Non-zero for little-endian bit ordering, {@code 0} for big-endian.
   * @param bits CRC width in bits (8..32).
   * @param poly Generator polynomial without the top bit.
   * @param size Table size ({@code 257} for byte-at-a-time lookup).
   */
  @Nullable
  public static int[] crcInit(int le, int bits, int poly, int size) {
    int[] m = new int[size];
    int i, j;
    int c;

    if (bits < 8 || bits > 32 || poly >= (1L << bits)) {
      return null;
    }
    if (size != 257 && size != 1024) {
      return null;
    }

    for (i = 0; i < 256; i++) {
      if (le != 0) {
        for (c = i, j = 0; j < 8; j++) {
          c = (c >> 1) ^ (poly & (-(c & 1)));
        }
        m[i] = c;
      } else {
        for (c = i << 24, j = 0; j < 8; j++) {
          c = (c << 1) ^ ((poly << (32 - bits)) & (c >> 31));
        }
        m[i] = swap32(c);
      }
    }
    m[256] = 1;
    return m;
  }

  /** Computes a CRC over {@code bytes[start .. start + length)} using table {@code m}. */
  public static int crc(@Nullable int[] m, int crc, byte[] bytes, int start, int length) {
    if (m == null || m.length < 255) {
      return -1;
    }
    int end = start + length;
    while (start < end) {
      crc = m[(crc ^ bytes[start++]) & 0xff] ^ (crc >>> 8);
    }
    return crc;
  }

  /** Computes the 16-bit Major Sync header checksum (CRC-16/0x002D XOR trailing LE16 word). */
  int checkSum16(byte[] buf, int start, int length) {
    int crc = crc(crc2D, 0, buf, start, length - 2);
    crc ^= toUInt16LE(buf, start + length - 2);
    return crc;
  }

  /**
   * Returns the byte length of the Major Sync payload (excluding the 4-byte {@link #MLP_SYNC_SIZE}
   * prefix), accounting for optional {@code extra_channel_meaning} extension words.
   */
  private static int getMajorSyncInfoSize(byte[] dataBuffer, int frameSize) {
    int infoPosition = MLP_SYNC_SIZE;
    int size = MAJOR_SYNC_INFO_SIZE_BASIC;
    if (frameSize < infoPosition + size) {
      return -1;
    }
    // Bit 0 at offset +25 is extra_channel_meaning_present; upper nibble of +26 is extension count.
    final int indexOfExtraChannelMeaningPresent = 25;
    boolean hasExtension = (dataBuffer[infoPosition + indexOfExtraChannelMeaningPresent] & 1) > 0;
    if (hasExtension) {
      int extensions = (dataBuffer[infoPosition + indexOfExtraChannelMeaningPresent + 1] & 0xFF) >> 4;
      size += 2 + extensions * 2;
    }
    return size;
  }

  /*
Value Sampling Rate
  0000 48 kHz
  0001 96 kHz
  0010 192 kHz
  1000 44.1 kHz
  1001 88.2 kHz
  1010 176.4 kHz
  Others reserved
 */
  /** Converts the 4-bit MLP/TrueHD {@code sampling_rate} code into Hz, or {@code 0} if reserved. */
  public static int getMlpSampleRate(int rateBits) {
    if (rateBits == 0xF) {
      return 0;
    }
    return (((rateBits & 8) != 0) ? 44100 : 48000) << (rateBits & 7);
  }

  // Channel counts contributed by each of the 13 TrueHD channel-assignment mask bits.
  public final static int[] TRUEHD_CHANNEL_COUNT = new int[]{
      // LR C LFE LRs LRvh LRc LRrs Cs Ts LRsd LRw Cvh LFE2
      2, 1, 1, 2, 2, 2, 2, 1, 1, 2, 2, 1, 1
  };
  // Channel count for each of the 11 DVD-Audio MLP channel assignment indices (0..10).
  private static final int[] MLP_CHANNEL_COUNT = {1, 2, 3, 4, 3, 4, 5, 3, 4, 5, 4};

  public static final int
      AV_CHAN_FRONT_LEFT = 0,
      AV_CHAN_FRONT_RIGHT = 1,
      AV_CHAN_FRONT_CENTER = 2,
      AV_CHAN_LOW_FREQUENCY = 3,
      AV_CHAN_BACK_LEFT = 4,
      AV_CHAN_BACK_RIGHT = 5,
      AV_CHAN_FRONT_LEFT_OF_CENTER = 6,
      AV_CHAN_FRONT_RIGHT_OF_CENTER = 7,
      AV_CHAN_BACK_CENTER = 8,
      AV_CHAN_SIDE_LEFT = 9,
      AV_CHAN_SIDE_RIGHT = 10,
      AV_CHAN_TOP_CENTER = 11,
      AV_CHAN_TOP_FRONT_LEFT = 12,
      AV_CHAN_TOP_FRONT_CENTER = 13,
      AV_CHAN_TOP_FRONT_RIGHT = 14,
      AV_CHAN_TOP_BACK_LEFT = 15,
      AV_CHAN_TOP_BACK_CENTER = 16,
      AV_CHAN_TOP_BACK_RIGHT = 17,
  /** Stereo downmix. */
  AV_CHAN_STEREO_LEFT = 29,
  /** See above. */
  AV_CHAN_STEREO_RIGHT = 30,
      AV_CHAN_WIDE_LEFT = 31,
      AV_CHAN_WIDE_RIGHT = 32,
      AV_CHAN_SURROUND_DIRECT_LEFT = 33,
      AV_CHAN_SURROUND_DIRECT_RIGHT = 34,
      AV_CHAN_LOW_FREQUENCY_2 = 35,
      AV_CHAN_TOP_SIDE_LEFT = 36,
      AV_CHAN_TOP_SIDE_RIGHT = 37,
      AV_CHAN_BOTTOM_FRONT_CENTER = 38,
      AV_CHAN_BOTTOM_FRONT_LEFT = 39,
      AV_CHAN_BOTTOM_FRONT_RIGHT = 40,
      AV_CHAN_SIDE_SURROUND_LEFT = 41,     ///<  +90 degrees, Lss, SiL
  AV_CHAN_SIDE_SURROUND_RIGHT = 42,    ///<  -90 degrees, Rss, SiR
  AV_CHAN_TOP_SURROUND_LEFT = 43,      ///< +110 degrees, Lvs, TpLS
  AV_CHAN_TOP_SURROUND_RIGHT = 44,     ///< -110 degrees, Rvs, TpRS

  /** Channel is empty can be safely skipped. */
  AV_CHAN_UNUSED = 0x200,

  /** Channel contains data, but its position is unknown. */
  AV_CHAN_UNKNOWN = 0x300,

  /**
   * Range of channels between AV_CHAN_AMBISONIC_BASE and
   * AV_CHAN_AMBISONIC_END represent Ambisonic components using the ACN system.
   *
   * Given a channel id `<i>` between AV_CHAN_AMBISONIC_BASE and
   * AV_CHAN_AMBISONIC_END (inclusive), the ACN index of the channel `<n>` is
   * `<n> = <i> - AV_CHAN_AMBISONIC_BASE`.
   *
   * @note these values are only used for AV_CHANNEL_ORDER_CUSTOM channel
   * orderings, the AV_CHANNEL_ORDER_AMBISONIC ordering orders the channels
   * implicitly by their position in the stream.
   */
  AV_CHAN_AMBISONIC_BASE = 0x400,
  // leave space for 1024 ids, which correspond to maximum order-32 harmonics,
  // which should be enough for the foreseeable use cases
  AV_CHAN_AMBISONIC_END  = 0x7ff;

  public static final long AV_CH_FRONT_LEFT             = 1L << AV_CHAN_FRONT_LEFT           ;
  public static final long AV_CH_FRONT_RIGHT            = 1L << AV_CHAN_FRONT_RIGHT          ;
  public static final long AV_CH_FRONT_CENTER           = 1L << AV_CHAN_FRONT_CENTER         ;
  public static final long AV_CH_LOW_FREQUENCY          = 1L << AV_CHAN_LOW_FREQUENCY        ;
  public static final long AV_CH_BACK_LEFT              = 1L << AV_CHAN_BACK_LEFT            ;
  public static final long AV_CH_BACK_RIGHT             = 1L << AV_CHAN_BACK_RIGHT           ;
  public static final long AV_CH_FRONT_LEFT_OF_CENTER   = 1L << AV_CHAN_FRONT_LEFT_OF_CENTER ;
  public static final long AV_CH_FRONT_RIGHT_OF_CENTER  = 1L << AV_CHAN_FRONT_RIGHT_OF_CENTER;
  public static final long AV_CH_BACK_CENTER            = 1L << AV_CHAN_BACK_CENTER          ;
  public static final long AV_CH_SIDE_LEFT              = 1L << AV_CHAN_SIDE_LEFT            ;
  public static final long AV_CH_SIDE_RIGHT             = 1L << AV_CHAN_SIDE_RIGHT           ;
  public static final long AV_CH_TOP_CENTER             = 1L << AV_CHAN_TOP_CENTER           ;
  public static final long AV_CH_TOP_FRONT_LEFT         = 1L << AV_CHAN_TOP_FRONT_LEFT       ;
  public static final long AV_CH_TOP_FRONT_CENTER       = 1L << AV_CHAN_TOP_FRONT_CENTER     ;
  public static final long AV_CH_TOP_FRONT_RIGHT        = 1L << AV_CHAN_TOP_FRONT_RIGHT      ;
  public static final long AV_CH_TOP_BACK_LEFT          = 1L << AV_CHAN_TOP_BACK_LEFT        ;
  public static final long AV_CH_TOP_BACK_CENTER        = 1L << AV_CHAN_TOP_BACK_CENTER      ;
  public static final long AV_CH_TOP_BACK_RIGHT         = 1L << AV_CHAN_TOP_BACK_RIGHT       ;
  public static final long AV_CH_STEREO_LEFT            = 1L << AV_CHAN_STEREO_LEFT          ;
  public static final long AV_CH_STEREO_RIGHT           = 1L << AV_CHAN_STEREO_RIGHT         ;
  public static final long AV_CH_WIDE_LEFT              = 1L << AV_CHAN_WIDE_LEFT            ;
  public static final long AV_CH_WIDE_RIGHT             = 1L << AV_CHAN_WIDE_RIGHT           ;
  public static final long AV_CH_SURROUND_DIRECT_LEFT   = 1L << AV_CHAN_SURROUND_DIRECT_LEFT ;
  public static final long AV_CH_SURROUND_DIRECT_RIGHT  = 1L << AV_CHAN_SURROUND_DIRECT_RIGHT;
  public static final long AV_CH_LOW_FREQUENCY_2        = 1L << AV_CHAN_LOW_FREQUENCY_2      ;
  public static final long AV_CH_TOP_SIDE_LEFT          = 1L << AV_CHAN_TOP_SIDE_LEFT        ;
  public static final long AV_CH_TOP_SIDE_RIGHT         = 1L << AV_CHAN_TOP_SIDE_RIGHT       ;
  public static final long AV_CH_BOTTOM_FRONT_CENTER    = 1L << AV_CHAN_BOTTOM_FRONT_CENTER  ;
  public static final long AV_CH_BOTTOM_FRONT_LEFT      = 1L << AV_CHAN_BOTTOM_FRONT_LEFT    ;
  public static final long AV_CH_BOTTOM_FRONT_RIGHT     = 1L << AV_CHAN_BOTTOM_FRONT_RIGHT   ;
  public static final long AV_CH_SIDE_SURROUND_LEFT     = 1L << AV_CHAN_SIDE_SURROUND_LEFT   ;
  public static final long AV_CH_SIDE_SURROUND_RIGHT    = 1L << AV_CHAN_SIDE_SURROUND_RIGHT  ;
  public static final long AV_CH_TOP_SURROUND_LEFT      = 1L << AV_CHAN_TOP_SURROUND_LEFT    ;
  public static final long AV_CH_TOP_SURROUND_RIGHT     = 1L << AV_CHAN_TOP_SURROUND_RIGHT   ;
  public final static long[] TRUEHD_LAYOUT = new long[]{
      AV_CH_FRONT_LEFT|AV_CH_FRONT_RIGHT,                     // LR
      AV_CH_FRONT_CENTER,                                     // C
      AV_CH_LOW_FREQUENCY,                                    // LFE
      AV_CH_SIDE_LEFT|AV_CH_SIDE_RIGHT,                       // LRs
      AV_CH_TOP_FRONT_LEFT|AV_CH_TOP_FRONT_RIGHT,             // LRvh
      AV_CH_FRONT_LEFT_OF_CENTER|AV_CH_FRONT_RIGHT_OF_CENTER, // LRc
      AV_CH_BACK_LEFT|AV_CH_BACK_RIGHT,                       // LRrs
      AV_CH_BACK_CENTER,                                      // Cs
      AV_CH_TOP_CENTER,                                       // Ts
      AV_CH_SURROUND_DIRECT_LEFT|AV_CH_SURROUND_DIRECT_RIGHT, // LRsd
      AV_CH_WIDE_LEFT|AV_CH_WIDE_RIGHT,                       // LRw
      AV_CH_TOP_FRONT_CENTER,                                 // Cvh
      AV_CH_LOW_FREQUENCY_2,                                  // LFE2
  };


  /** Returns the total channel count for a 13-bit TrueHD {@code channel_assignment} mask. */
  public static int getTruehdChannelNum(int channelMap) {
    int channelCount = 0;
    for (int i = 0; i < 13; i++) {
      channelCount += TRUEHD_CHANNEL_COUNT[i] * ((channelMap >> i) & 1);
    }
    return channelCount;
  }

  /** Returns the FFmpeg channel layout bitmask for a 13-bit TrueHD {@code channel_assignment}. */
  public static long getTruehdLayout(int channelMap) {
    long layout = 0;
    for (int i = 0; i < 13; i++) {
      layout |= TRUEHD_LAYOUT[i] * ((channelMap >> i) & 1);
    }
    return layout;
  }

  /** Returns {@code true} if {@code bytes[offset..offset + 1]} equals {@link #SYNC_WORD_AC3}. */
  public static boolean isAc3SyncWord(@NonNull byte[] bytes, int offset, int limit) {
    return limit - offset >= 2
        && bytes[offset] == (byte) ((SYNC_WORD_AC3 >> 8) & 0xff)
        && bytes[offset + 1] == (byte) (SYNC_WORD_AC3 & 0xff);
  }

  /** Returns {@code true} if {@code dWord} equals {@link #SYNC_DWORD_TRUEHD} ({@code 0xF8726FBA}). */
  public static boolean isTrueHDSyncDWord(int dWord) {
    return dWord == SYNC_DWORD_TRUEHD;
  }

  /** Returns {@code true} if {@code dWord} is a TrueHD ({@code 0xBA}) or MLP ({@code 0xBB}) sync. */
  public static boolean isMlpOrTrueHDSyncDWord(int dWord) {
    return dWord == SYNC_DWORD_TRUEHD || dWord == SYNC_DWORD_MLP;
  }

  /**
   * Validates the CRC-16 checksum and parses stream parameters from a TrueHD ({@code 0xBA}) or
   * DVD-Audio MLP ({@code 0xBB}) Major Sync access unit.
   */
  @Nullable
  private MajorSyncInfo parseMlpMajorSyncInfo(byte[] buffer, int frameSize) {
    // majorSyncInfoSize excludes substream_directory and MLP_SYNC_SIZE.
    int majorSyncInfoSize = getMajorSyncInfoSize(buffer, frameSize);
    if (majorSyncInfoSize < 0) {
      return null;
    }
    int headerSize = majorSyncInfoSize + MLP_SYNC_SIZE;
    if (frameSize < headerSize) {
      return null;
    }

    int checksumCalculated = checkSum16(buffer, MLP_SYNC_SIZE, majorSyncInfoSize - 2);
    int checksum = toUInt16LE(buffer, headerSize - 2);
    if (checksumCalculated != checksum) {
      return null;
    }

    headerScratchBits.reset(buffer, headerSize);
    // mlp_sync (access_unit_length + input_timing)
    headerScratchBits.skipBits(32);
    if (headerScratchBits.readBits(24) != SYNC_MAJOR) {
      return null;
    }

    // 0xBA (TRUEHD) or 0xBB (MLP for DVD-Audio)
    int streamType = headerScratchBits.readBits(8);
    if (streamType != MajorSyncInfo.STREAM_TYPE_TRUEHD
        && streamType != MajorSyncInfo.STREAM_TYPE_MLP) {
      return null;
    }

    String mimeType;
    int sampleRate;
    int channelCount;
    int accessUnitSize;
    boolean sixteenChannels = false;

    if (streamType == MajorSyncInfo.STREAM_TYPE_TRUEHD) {
      mimeType = MimeTypes.AUDIO_TRUEHD;
      // format_info(32-bit) for TrueHD
      int samplingRateValue = headerScratchBits.readBits(4);
      sampleRate = getMlpSampleRate(samplingRateValue);
      if (sampleRate == 0) {
        return null;
      }
      // 6ch_multichannel_type(1), 8ch_multichannel_type(1), reserved(2),
      // 2ch_presentation_channel_modifier(2), 6ch_presentation_channel_modifier(2)
      headerScratchBits.skipBits(1 + 1 + 2 + 2 + 2);
      // 6ch_presentation_channel_assignment(5)
      int channelsThdStream1 = getTruehdChannelNum(headerScratchBits.readBits(5));
      // 8ch_presentation_channel_modifier(2)
      headerScratchBits.skipBits(2);
      // 8ch_presentation_channel_assignment(13)
      int channelsThdStream2 = getTruehdChannelNum(headerScratchBits.readBits(13));
      accessUnitSize = 40 << (samplingRateValue & 7);
      // signature(16) (0xB752), flags(16), reserved(16)
      headerScratchBits.skipBits(16 + 16 + 16);
      // variable_rate(1)
      headerScratchBits.skipBit();
      // peak_data_rate(15)
      int peakBitrate = (headerScratchBits.readBits(15) * sampleRate + 8) >> 4;
      // substreams(4)
      int substreamsNum = headerScratchBits.readBits(4);
      // reserved(2), extended_substream_info(2)
      headerScratchBits.skipBits(2 + 2);
      // substream_info(8)
      int substreamInfo = headerScratchBits.readBits(8);
      sixteenChannels = (substreamInfo & 0x80) != 0;
      channelCount =
          sixteenChannels
              ? 8
              : (channelsThdStream2 > 0 ? channelsThdStream2 : channelsThdStream1);

      int parsedFrameSize = toUInt16((byte) (buffer[0] & 0xf), buffer[1]) * 2;
      return new MajorSyncInfo(
          mimeType,
          sixteenChannels,
          streamType,
          channelCount,
          sampleRate,
          parsedFrameSize,
          accessUnitSize,
          peakBitrate,
          substreamsNum);
    } else {
      // STREAM_TYPE_MLP (0xBB - DVD-Audio)
      mimeType = MimeTypes.AUDIO_MLP;
      // quantization_word_length_1(4), quantization_word_length_2(4)
      headerScratchBits.skipBits(4 + 4);
      // sampling_frequency_1(4)
      int samplingRateValue = headerScratchBits.readBits(4);
      sampleRate = getMlpSampleRate(samplingRateValue);
      if (sampleRate == 0) {
        return null;
      }
      // sampling_frequency_2(4), reserved(4), multi_channel_type(4)
      headerScratchBits.skipBits(4 + 4 + 4);
      // channel_assignment(8)
      int channelAssignment = headerScratchBits.readBits(8);
      if (channelAssignment >= MLP_CHANNEL_COUNT.length) {
        return null;
      }
      channelCount = MLP_CHANNEL_COUNT[channelAssignment];
      accessUnitSize = 40 << (samplingRateValue & 7);
      // signature(16) (0xB752), flags(16), reserved(16)
      headerScratchBits.skipBits(16 + 16 + 16);
      // variable_rate(1)
      headerScratchBits.skipBit();
      // peak_data_rate(15)
      int peakBitrate = (headerScratchBits.readBits(15) * sampleRate + 8) >> 4;
      // substreams(4)
      int substreamsNum = headerScratchBits.readBits(4);

      int parsedFrameSize = toUInt16((byte) (buffer[0] & 0xf), buffer[1]) * 2;
      return new MajorSyncInfo(
          mimeType,
          /* sixteenChannels= */ false,
          streamType,
          channelCount,
          sampleRate,
          parsedFrameSize,
          accessUnitSize,
          peakBitrate,
          substreamsNum);
    }
  }

  /** Converts two big-endian bytes into an unsigned 16-bit integer. */
  public static int toUInt16(byte byteHigh, byte byteLow) {
    return ((byteHigh & 0xff) << 8) | (byteLow & 0xff);
  }

  /** Reads an unsigned 16-bit little-endian integer from {@code bytes[start..start + 1]}. */
  public static int toUInt16LE(byte[] bytes, int start) {
    checkArgument(start + 2 <= bytes.length);
    return (bytes[start + 1] & 0xff) << 8 | (bytes[start] & 0xff);
  }

  /** Reads an unsigned 64-bit big-endian integer from {@code bytes[start..start + 7]}. */
  public static long toUInt64BE(byte[] bytes, int start) {
    checkArgument(start + 8 <= bytes.length);
    long l = 0;
    for (int i = start; i < start + 8; i++) {
      l = (l << 8) | (bytes[i] & 0xff);
    }
    return l;
  }
}
