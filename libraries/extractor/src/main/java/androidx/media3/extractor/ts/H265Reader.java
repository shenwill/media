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

import static androidx.media3.extractor.DolbyVisionElTypeEntry.DV_EL_FEL;
import static androidx.media3.extractor.DolbyVisionElTypeEntry.DV_EL_MEL;
import static androidx.media3.extractor.DolbyVisionElTypeEntry.DV_EL_UNKNOWN;

import android.util.LongSparseArray;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Assertions;
import androidx.media3.common.util.CodecSpecificDataUtil;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.container.NalUnitUtil;
import androidx.media3.extractor.DolbyVisionElTypeEntry;
import androidx.media3.extractor.DolbyVisionElTypeEntry.DvElType;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import org.checkerframework.checker.nullness.qual.EnsuresNonNull;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;
import org.checkerframework.checker.nullness.qual.RequiresNonNull;

/** Parses a continuous H.265 byte stream and extracts individual frames. */
@UnstableApi
public final class H265Reader implements ElementaryStreamReader {

  private static final String TAG = "H265Reader";
  private static final int MAX_PENDING_RPUS = 128;
  private static final int MAX_PENDING_BL_FRAMES = 48;

  // nal_unit_type values from H.265/HEVC (2014) Table 7-1.
  private static final int RASL_R = 9;
  private static final int BLA_W_LP = 16;
  private static final int CRA_NUT = 21;
  private static final int VPS_NUT = 32;
  private static final int SPS_NUT = 33;
  private static final int PPS_NUT = 34;
  private static final int AUD_NUT = 35;
  private static final int PREFIX_SEI_NUT = 39;
  private static final int SUFFIX_SEI_NUT = 40;

  private static final class PendingBlFrame {
    final long ptsUs;
    @C.BufferFlags final int flags;
    final byte[] blData;

    PendingBlFrame(long ptsUs, @C.BufferFlags int flags, byte[] blData) {
      this.ptsUs = ptsUs;
      this.flags = flags;
      this.blData = blData;
    }
  }

  private final SeiReader seiReader;

  private @MonotonicNonNull String formatId;
  private @MonotonicNonNull TrackOutput output;
  private @MonotonicNonNull SampleReader sampleReader;

  // State that should not be reset on seek.
  private boolean hasOutputFormat;
  private boolean isDolbyVision;
  private boolean convertDvToProfile8;
  private @DvElType int dvElType;

  // State that should be reset on seek.
  private final boolean[] prefixFlags;
  private final NalUnitTargetBuffer vps;
  private final NalUnitTargetBuffer sps;
  private final NalUnitTargetBuffer pps;
  private final NalUnitTargetBuffer prefixSei;
  private final NalUnitTargetBuffer suffixSei;
  private final LongSparseArray<byte[]> pendingRpus;
  private final ArrayDeque<PendingBlFrame> pendingBlFrames;
  private final ParsableByteArray scratchArray;
  private byte[] dvStreamBuffer;
  private int dvStreamBufferLength;
  private long totalBytesWritten;
  private boolean waitingForKeyframe;

  // Per packet state that gets reset at the start of each packet.
  private long pesTimeUs;

  // Scratch variables to avoid allocations.
  private final ParsableByteArray seiWrapper;

  /**
   * @param seiReader An SEI reader for consuming closed caption channels.
   */
  public H265Reader(SeiReader seiReader) {
    this.seiReader = seiReader;
    prefixFlags = new boolean[3];
    vps = new NalUnitTargetBuffer(VPS_NUT, 128);
    sps = new NalUnitTargetBuffer(SPS_NUT, 128);
    pps = new NalUnitTargetBuffer(PPS_NUT, 128);
    prefixSei = new NalUnitTargetBuffer(PREFIX_SEI_NUT, 128);
    suffixSei = new NalUnitTargetBuffer(SUFFIX_SEI_NUT, 128);
    pendingRpus = new LongSparseArray<>();
    pendingBlFrames = new ArrayDeque<>();
    scratchArray = new ParsableByteArray();
    dvStreamBuffer = new byte[512 * 1024];
    waitingForKeyframe = true;
    pesTimeUs = C.TIME_UNSET;
    seiWrapper = new ParsableByteArray();
  }

  public void setDolbyVision(boolean isDolbyVision, boolean convertToProfile8) {
    this.isDolbyVision = isDolbyVision;
    this.convertDvToProfile8 = convertToProfile8;
  }

  public void onDolbyVisionRpu(
      long ptsUs, byte[] rpuNalWithStartCode, @DvElType int detectedElType) {
    if (detectedElType == DV_EL_FEL) {
      this.dvElType = DV_EL_FEL;
    } else if (detectedElType == DV_EL_MEL && this.dvElType != DV_EL_FEL) {
      this.dvElType = DV_EL_MEL;
    }

    if (rpuNalWithStartCode == null || rpuNalWithStartCode.length <= 6) {
      return;
    }

    if (pendingRpus.size() >= MAX_PENDING_RPUS) {
      pendingRpus.removeAt(0);
    }
    pendingRpus.put(ptsUs, rpuNalWithStartCode);
    if (sampleReader != null) {
      sampleReader.drainReadyPendingBlFrames(/* forceFlushAll= */ false);
    }
  }

  @Override
  public void seek() {
    totalBytesWritten = 0;
    dvStreamBufferLength = 0;
    waitingForKeyframe = true;
    pesTimeUs = C.TIME_UNSET;
    NalUnitUtil.clearPrefixFlags(prefixFlags);
    vps.reset();
    sps.reset();
    pps.reset();
    prefixSei.reset();
    suffixSei.reset();
    pendingRpus.clear();
    pendingBlFrames.clear();
    if (sampleReader != null) {
      sampleReader.reset();
    }
  }

  @Override
  public void createTracks(ExtractorOutput extractorOutput, TrackIdGenerator idGenerator) {
    idGenerator.generateNewId();
    formatId = idGenerator.getFormatId();
    output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_VIDEO);
    sampleReader = new SampleReader(output);
    seiReader.createTracks(extractorOutput, idGenerator);
  }

  @Override
  public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
    // TODO (Internal b/32267012): Consider using random access indicator.
    this.pesTimeUs = pesTimeUs;
  }

  @Override
  public void consume(ParsableByteArray data) {
    assertTracksCreated();

    while (data.bytesLeft() > 0) {
      int offset = data.getPosition();
      int limit = data.limit();
      byte[] dataArray = data.getData();

      // Append the data to the buffer.
      int incomingBytes = data.bytesLeft();
      totalBytesWritten += incomingBytes;
      if (isDolbyVision) {
        if (dvStreamBufferLength + incomingBytes > dvStreamBuffer.length) {
          dvStreamBuffer =
              Arrays.copyOf(
                  dvStreamBuffer,
                  Math.max(dvStreamBuffer.length * 2, dvStreamBufferLength + incomingBytes));
        }
        data.readBytes(dvStreamBuffer, dvStreamBufferLength, incomingBytes);
        dvStreamBufferLength += incomingBytes;
      } else {
        output.sampleData(data, incomingBytes);
      }

      // Scan the appended data, processing NAL units as they are encountered
      while (offset < limit) {
        int nalUnitOffset = NalUnitUtil.findNalUnit(dataArray, offset, limit, prefixFlags);

        if (nalUnitOffset == limit) {
          // We've scanned to the end of the data without finding the start of another NAL unit.
          nalUnitData(dataArray, offset, limit);
          return;
        }

        // We've seen the start of a NAL unit of the following type.
        int nalUnitType = NalUnitUtil.getH265NalUnitType(dataArray, nalUnitOffset);

        // This is the number of bytes from the current offset to the start of the next NAL unit.
        // It may be negative if the NAL unit started in the previously consumed data.
        int lengthToNalUnit = nalUnitOffset - offset;
        if (lengthToNalUnit > 0) {
          nalUnitData(dataArray, offset, nalUnitOffset);
        }

        int bytesWrittenPastPosition = limit - nalUnitOffset;
        long absolutePosition = totalBytesWritten - bytesWrittenPastPosition;
        // Indicate the end of the previous NAL unit. If the length to the start of the next unit
        // is negative then we wrote too many bytes to the NAL buffers. Discard the excess bytes
        // when notifying that the unit has ended.
        endNalUnit(
            absolutePosition,
            bytesWrittenPastPosition,
            lengthToNalUnit < 0 ? -lengthToNalUnit : 0,
            pesTimeUs);
        // Indicate the start of the next NAL unit.
        startNalUnit(absolutePosition, bytesWrittenPastPosition, nalUnitType, pesTimeUs);
        // Continue scanning the data.
        offset = nalUnitOffset + 3;
      }
    }
  }

  @Override
  public void packetFinished(boolean isEndOfInput) {
    assertTracksCreated();
    if (isEndOfInput) {
      sampleReader.end(totalBytesWritten);
    }
  }

  @RequiresNonNull("sampleReader")
  private void startNalUnit(long position, int offset, int nalUnitType, long pesTimeUs) {
    sampleReader.startNalUnit(position, offset, nalUnitType, pesTimeUs, hasOutputFormat);
    if (!hasOutputFormat) {
      vps.startNalUnit(nalUnitType);
      sps.startNalUnit(nalUnitType);
      pps.startNalUnit(nalUnitType);
    }
    prefixSei.startNalUnit(nalUnitType);
    suffixSei.startNalUnit(nalUnitType);
  }

  @RequiresNonNull("sampleReader")
  private void nalUnitData(byte[] dataArray, int offset, int limit) {
    sampleReader.readNalUnitData(dataArray, offset, limit);
    if (!hasOutputFormat) {
      vps.appendToNalUnit(dataArray, offset, limit);
      sps.appendToNalUnit(dataArray, offset, limit);
      pps.appendToNalUnit(dataArray, offset, limit);
    }
    prefixSei.appendToNalUnit(dataArray, offset, limit);
    suffixSei.appendToNalUnit(dataArray, offset, limit);
  }

  @RequiresNonNull({"output", "sampleReader"})
  private void endNalUnit(long position, int offset, int discardPadding, long pesTimeUs) {
    sampleReader.endNalUnit(position, offset, hasOutputFormat);
    if (!hasOutputFormat) {
      vps.endNalUnit(discardPadding);
      sps.endNalUnit(discardPadding);
      pps.endNalUnit(discardPadding);
    }
    if (prefixSei.endNalUnit(discardPadding)) {
      int unescapedLength = NalUnitUtil.unescapeStream(prefixSei.nalData, prefixSei.nalLength);
      seiWrapper.reset(prefixSei.nalData, unescapedLength);

      // Skip the NAL prefix and type.
      seiWrapper.skipBytes(5);
      seiReader.consume(pesTimeUs, seiWrapper);
    }
    if (suffixSei.endNalUnit(discardPadding)) {
      int unescapedLength = NalUnitUtil.unescapeStream(suffixSei.nalData, suffixSei.nalLength);
      seiWrapper.reset(suffixSei.nalData, unescapedLength);

      // Skip the NAL prefix and type.
      seiWrapper.skipBytes(5);
      seiReader.consume(pesTimeUs, seiWrapper);
    }
  }

  private static Format parseMediaFormat(
      @Nullable String formatId,
      NalUnitTargetBuffer vps,
      NalUnitTargetBuffer sps,
      NalUnitTargetBuffer pps,
      boolean isDolbyVision,
      boolean convertDvToProfile8,
      @DvElType int dvElType) {
    // Build codec-specific data.
    byte[] csdData = new byte[vps.nalLength + sps.nalLength + pps.nalLength];
    System.arraycopy(vps.nalData, 0, csdData, 0, vps.nalLength);
    System.arraycopy(sps.nalData, 0, csdData, vps.nalLength, sps.nalLength);
    System.arraycopy(pps.nalData, 0, csdData, vps.nalLength + sps.nalLength, pps.nalLength);

    // Skip the 3-byte NAL unit start code synthesised by the NalUnitTargetBuffer constructor.
    NalUnitUtil.H265SpsData spsData =
        NalUnitUtil.parseH265SpsNalUnit(sps.nalData, /* nalOffset= */ 3, sps.nalLength);

    String codecs;
    if (isDolbyVision) {
      codecs = convertDvToProfile8 ? "dvhe.08.06" : "dvhe.07.06";
    } else {
      codecs =
          CodecSpecificDataUtil.buildHevcCodecString(
              spsData.generalProfileSpace,
              spsData.generalTierFlag,
              spsData.generalProfileIdc,
              spsData.generalProfileCompatibilityFlags,
              spsData.constraintBytes,
              spsData.generalLevelIdc);
    }

    String sampleMimeType = isDolbyVision ? MimeTypes.VIDEO_DOLBY_VISION : MimeTypes.VIDEO_H265;

    Format.Builder builder =
        new Format.Builder()
            .setId(formatId)
            .setSampleMimeType(sampleMimeType)
            .setCodecs(codecs)
            .setFrameRate(spsData.frameRate)
            .setWidth(spsData.width)
            .setHeight(spsData.height)
            .setColorInfo(
                new ColorInfo.Builder()
                    .setColorSpace(spsData.colorSpace)
                    .setColorRange(spsData.colorRange)
                    .setColorTransfer(spsData.colorTransfer)
                    .setLumaBitdepth(spsData.bitDepthLumaMinus8 + 8)
                    .setChromaBitdepth(spsData.bitDepthChromaMinus8 + 8)
                    .build())
            .setPixelWidthHeightRatio(spsData.pixelWidthHeightRatio)
            .setInitializationData(Collections.singletonList(csdData));

    if (isDolbyVision && dvElType != DV_EL_UNKNOWN) {
      builder.setLabel(dvElType == DV_EL_FEL ? "FEL" : "MEL");
      builder.setMetadata(new Metadata(new DolbyVisionElTypeEntry(dvElType)));
    }

    return builder.build();
  }

  @EnsuresNonNull({"output", "sampleReader"})
  private void assertTracksCreated() {
    Assertions.checkStateNotNull(output);
    Util.castNonNull(sampleReader);
  }

  private final class SampleReader {

    /**
     * Offset in bytes of the first_slice_segment_in_pic_flag in a NAL unit containing a
     * slice_segment_layer_rbsp.
     */
    private static final int FIRST_SLICE_FLAG_OFFSET = 2;

    private final TrackOutput output;

    // Per NAL unit state. A sample consists of one or more NAL units.
    private long nalUnitPosition;
    private boolean nalUnitHasKeyframeData;
    private int nalUnitBytesRead;
    private long nalUnitTimeUs;
    private boolean lookingForFirstSliceFlag;
    private boolean isFirstSlice;
    private boolean isFirstPrefixNalUnit;

    // Per sample state that gets reset at the start of each sample.
    private boolean readingSample;
    private boolean readingPrefix;
    private long samplePosition;
    private long sampleTimeUs;
    private boolean sampleIsKeyframe;
    private long lastEmittedPtsUs;

    public SampleReader(TrackOutput output) {
      this.output = output;
      this.lastEmittedPtsUs = C.TIME_UNSET;
    }

    public void reset() {
      lookingForFirstSliceFlag = false;
      isFirstSlice = false;
      isFirstPrefixNalUnit = false;
      readingSample = false;
      readingPrefix = false;
      lastEmittedPtsUs = C.TIME_UNSET;
    }

    public void startNalUnit(
        long position, int offset, int nalUnitType, long pesTimeUs, boolean hasOutputFormat) {
      isFirstSlice = false;
      isFirstPrefixNalUnit = false;
      nalUnitTimeUs = pesTimeUs;
      nalUnitBytesRead = 0;
      nalUnitPosition = position;

      if (!isVclBodyNalUnit(nalUnitType)) {
        if (readingSample && !readingPrefix) {
          if (hasOutputFormat) {
            outputSample(offset);
          } else if (isDolbyVision) {
            discardDvBufferBefore(position);
          }
          readingSample = false;
        }
        if (isPrefixNalUnit(nalUnitType)) {
          isFirstPrefixNalUnit = !readingPrefix;
          readingPrefix = true;
        }
      }

      // Look for the first slice flag if this NAL unit contains a slice_segment_layer_rbsp.
      nalUnitHasKeyframeData = (nalUnitType >= BLA_W_LP && nalUnitType <= CRA_NUT);
      lookingForFirstSliceFlag = nalUnitHasKeyframeData || nalUnitType <= RASL_R;
    }

    public void readNalUnitData(byte[] data, int offset, int limit) {
      if (lookingForFirstSliceFlag) {
        int headerOffset = offset + FIRST_SLICE_FLAG_OFFSET - nalUnitBytesRead;
        if (headerOffset < limit) {
          isFirstSlice = (data[headerOffset] & 0x80) != 0;
          lookingForFirstSliceFlag = false;
        } else {
          nalUnitBytesRead += limit - offset;
        }
      }
    }

    public void endNalUnit(long position, int offset, boolean currentHasOutputFormat) {
      if (!currentHasOutputFormat
          && isFirstSlice
          && vps.isCompleted()
          && sps.isCompleted()
          && pps.isCompleted()
          && (!isDolbyVision || dvElType != DV_EL_UNKNOWN)) {
        output.format(
            parseMediaFormat(
                formatId, vps, sps, pps, isDolbyVision, convertDvToProfile8, dvElType));
        hasOutputFormat = true;
        currentHasOutputFormat = true;
      }

      if (readingPrefix && isFirstSlice) {
        // This sample has parameter sets. Reset the key-frame flag based on the first slice.
        sampleIsKeyframe = nalUnitHasKeyframeData;
        readingPrefix = false;
      } else if (isFirstPrefixNalUnit || isFirstSlice) {
        // This NAL unit is at the start of a new sample (access unit).
        if (currentHasOutputFormat && readingSample) {
          // Output the sample ending before this NAL unit.
          int nalUnitLength = (int) (position - nalUnitPosition);
          outputSample(offset + nalUnitLength);
        } else if (isDolbyVision && !currentHasOutputFormat) {
          if (!readingSample) {
            discardDvBufferBefore(nalUnitPosition);
          }
        } else if (isDolbyVision) {
          discardDvBufferBefore(nalUnitPosition);
        }
        samplePosition = nalUnitPosition;
        sampleTimeUs = nalUnitTimeUs;
        sampleIsKeyframe = nalUnitHasKeyframeData;
        readingSample = true;
      }
    }

    private void outputSample(int offset) {
      if (sampleTimeUs == C.TIME_UNSET) {
        return;
      }
      @C.BufferFlags int flags = sampleIsKeyframe ? C.BUFFER_FLAG_KEY_FRAME : 0;
      int size = (int) (nalUnitPosition - samplePosition);

      if (isDolbyVision) {
        int sampleEndInBuf = dvStreamBufferLength - offset;
        int sampleStartInBuf = sampleEndInBuf - size;

        if (waitingForKeyframe && !sampleIsKeyframe) {
          compactDvBufferAfter(sampleEndInBuf);
          return;
        }
        waitingForKeyframe = false;

        if (sampleStartInBuf >= 0 && size > 0) {
          byte[] blCopy = Arrays.copyOfRange(dvStreamBuffer, sampleStartInBuf, sampleEndInBuf);
          pendingBlFrames.addLast(new PendingBlFrame(sampleTimeUs, flags, blCopy));
          compactDvBufferAfter(sampleEndInBuf);
          drainReadyPendingBlFrames(/* forceFlushAll= */ false);
        }
        return;
      }

      if (waitingForKeyframe) {
        if (!sampleIsKeyframe) {
          return;
        }
        waitingForKeyframe = false;
      }

      output.sampleMetadata(sampleTimeUs, flags, size, offset, null);
    }

    @Nullable
    private byte[] findAndRemoveClosestRpu(long targetPtsUs) {
      byte[] exact = pendingRpus.get(targetPtsUs);
      if (exact != null) {
        pendingRpus.remove(targetPtsUs);
        return exact;
      }
      int bestIdx = -1;
      long bestDiff = Long.MAX_VALUE;
      for (int i = 0; i < pendingRpus.size(); i++) {
        long diff = Math.abs(pendingRpus.keyAt(i) - targetPtsUs);
        if (diff <= 10L && diff < bestDiff) {
          bestDiff = diff;
          bestIdx = i;
        }
      }
      if (bestIdx >= 0) {
        byte[] matched = pendingRpus.valueAt(bestIdx);
        pendingRpus.removeAt(bestIdx);
        return matched;
      }
      return null;
    }

    private void pruneStaleRpus(long emittedPtsUs) {
      for (int i = pendingRpus.size() - 1; i >= 0; i--) {
        if (pendingRpus.keyAt(i) < emittedPtsUs - 2_000_000L) {
          pendingRpus.removeAt(i);
        }
      }
    }

    public void drainReadyPendingBlFrames(boolean forceFlushAll) {
      if (!hasOutputFormat) {
        return;
      }
      while (!pendingBlFrames.isEmpty()) {
        PendingBlFrame front = pendingBlFrames.peekFirst();
        byte[] rpu = findAndRemoveClosestRpu(front.ptsUs);
        boolean isSamePtsContinuation = (front.ptsUs == lastEmittedPtsUs);
        if (rpu == null
            && !isSamePtsContinuation
            && !forceFlushAll
            && pendingBlFrames.size() < MAX_PENDING_BL_FRAMES) {
          break;
        }
        pendingBlFrames.removeFirst();

        if (rpu == null && !isSamePtsContinuation) {
          long minPendingRpu = pendingRpus.size() > 0 ? pendingRpus.keyAt(0) : -1L;
          long maxPendingRpu =
              pendingRpus.size() > 0 ? pendingRpus.keyAt(pendingRpus.size() - 1) : -1L;
          Log.w(
              TAG,
              "Missing RPU for BL frame ptsUs="
                  + front.ptsUs
                  + ", pendingBl="
                  + pendingBlFrames.size()
                  + ", pendingRpus="
                  + pendingRpus.size()
                  + " ["
                  + minPendingRpu
                  + ".."
                  + maxPendingRpu
                  + "]");
        }

        scratchArray.reset(front.blData);
        output.sampleData(scratchArray, front.blData.length);

        int finalSize = front.blData.length;
        if (rpu != null) {
          scratchArray.reset(rpu);
          output.sampleData(scratchArray, rpu.length);
          finalSize += rpu.length;
        }

        output.sampleMetadata(front.ptsUs, front.flags, finalSize, /* offset= */ 0, null);
        lastEmittedPtsUs = front.ptsUs;
        pruneStaleRpus(front.ptsUs);
      }
    }

    private void compactDvBufferAfter(int consumedEndInBuf) {
      if (consumedEndInBuf <= 0) {
        return;
      }
      if (consumedEndInBuf >= dvStreamBufferLength) {
        dvStreamBufferLength = 0;
        return;
      }
      int remainingLookahead = dvStreamBufferLength - consumedEndInBuf;
      System.arraycopy(dvStreamBuffer, consumedEndInBuf, dvStreamBuffer, 0, remainingLookahead);
      dvStreamBufferLength = remainingLookahead;
    }

    private void discardDvBufferBefore(long streamPosition) {
      int bytesAlreadyAfterPosition = (int) (totalBytesWritten - streamPosition);
      if (bytesAlreadyAfterPosition <= 0) {
        dvStreamBufferLength = 0;
        return;
      }
      int discardCount = dvStreamBufferLength - bytesAlreadyAfterPosition;
      if (discardCount > 0 && discardCount < dvStreamBufferLength) {
        System.arraycopy(
            dvStreamBuffer, discardCount, dvStreamBuffer, 0, bytesAlreadyAfterPosition);
        dvStreamBufferLength = bytesAlreadyAfterPosition;
      }
    }

    public void end(long position) {
      // Output a final sample with the NAL units currently held
      if (!hasOutputFormat
          && output != null
          && vps.isCompleted()
          && sps.isCompleted()
          && pps.isCompleted()) {
        output.format(
            parseMediaFormat(
                formatId, vps, sps, pps, isDolbyVision, convertDvToProfile8, dvElType));
        hasOutputFormat = true;
      }
      nalUnitPosition = position;
      outputSample(/* offset= */ 0);
      drainReadyPendingBlFrames(/* forceFlushAll= */ true);
      readingSample = false;
    }

    /** Returns whether a NAL unit type is one that occurs before any VCL NAL units in a sample. */
    private boolean isPrefixNalUnit(int nalUnitType) {
      return (VPS_NUT <= nalUnitType && nalUnitType <= AUD_NUT) || nalUnitType == PREFIX_SEI_NUT;
    }

    /** Returns whether a NAL unit type is one that occurs in the VLC body of a sample. */
    private boolean isVclBodyNalUnit(int nalUnitType) {
      return nalUnitType < VPS_NUT || nalUnitType == SUFFIX_SEI_NUT;
    }
  }
}
