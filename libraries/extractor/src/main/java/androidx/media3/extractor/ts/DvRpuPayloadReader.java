package androidx.media3.extractor.ts;

import static androidx.media3.extractor.DolbyVisionElTypeEntry.DV_EL_UNKNOWN;

import androidx.media3.common.C;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.extractor.DolbyVisionElTypeEntry;
import androidx.media3.extractor.DvRpuConverter;
import androidx.media3.extractor.ExtractorOutput;

import java.util.Arrays;

final class DvRpuPayloadReader implements TsPayloadReader {

    private static final int NAL_UNIT_TYPE_UNSPEC62 = 62;

    private final H265Reader h265Reader;
    private final boolean convertToProfile8;
    private final ParsableBitArray pesScratch = new ParsableBitArray(new byte[10]);
    private final int[] elTypeScratch = new int[1];
    private TimestampAdjuster timestampAdjuster;
    private byte[] pesBuffer = new byte[65536];
    private int pesLength;
    private long currentPtsUs = C.TIME_UNSET;
    private boolean rpuEmittedForCurrentPes;
    private @DolbyVisionElTypeEntry.DvElType int detectedElType = DV_EL_UNKNOWN;

    public DvRpuPayloadReader(H265Reader h265Reader, boolean convertToProfile8) {
        this.h265Reader = h265Reader;
        this.convertToProfile8 = convertToProfile8;
    }

    @Override
    public void init(
        TimestampAdjuster timestampAdjuster,
        ExtractorOutput extractorOutput,
        TrackIdGenerator idGenerator) {
        this.timestampAdjuster = timestampAdjuster;
    }

    @Override
    public void seek() {
        pesLength = 0;
        currentPtsUs = C.TIME_UNSET;
        rpuEmittedForCurrentPes = false;
    }

    public void flush() {
        if (!rpuEmittedForCurrentPes && pesLength > 0 && currentPtsUs != C.TIME_UNSET) {
            tryExtractAndForwardRpu(pesBuffer, pesLength, currentPtsUs, /* isEndOfPes= */ true);
        }
        pesLength = 0;
        currentPtsUs = C.TIME_UNSET;
        rpuEmittedForCurrentPes = false;
    }

    @Override
    public void consume(ParsableByteArray data, @Flags int flags) {
        if ((flags & FLAG_PAYLOAD_UNIT_START_INDICATOR) != 0) {
            flush();
            currentPtsUs = parsePesHeaderAndGetPtsUs(data);
        }

        int bytesToCopy = data.bytesLeft();
        if (bytesToCopy > 0) {
            if (pesLength + bytesToCopy > pesBuffer.length) {
                pesBuffer =
                    Arrays.copyOf(pesBuffer, Math.max(pesBuffer.length * 2, pesLength + bytesToCopy));
            }
            data.readBytes(pesBuffer, pesLength, bytesToCopy);
            pesLength += bytesToCopy;

            if (!rpuEmittedForCurrentPes && currentPtsUs != C.TIME_UNSET) {
                tryExtractAndForwardRpu(pesBuffer, pesLength, currentPtsUs, /* isEndOfPes= */ false);
            }
        }
    }

    private long parsePesHeaderAndGetPtsUs(ParsableByteArray data) {
        if (data.bytesLeft() < 9) {
            return C.TIME_UNSET;
        }
        int startCodePrefix = data.readUnsignedInt24();
        if (startCodePrefix != 0x000001) {
            return C.TIME_UNSET;
        }
        data.skipBytes(3);
        data.readBytes(pesScratch, 3);
        pesScratch.skipBits(8);
        int ptsDtsFlags = pesScratch.readBits(2);
        pesScratch.skipBits(6);
        int headerDataLength = pesScratch.readBits(8);
        int headerEndPos = data.getPosition() + headerDataLength;

        long ptsUs = C.TIME_UNSET;
        if ((ptsDtsFlags & 0x02) != 0 && data.bytesLeft() >= 5) {
            data.readBytes(pesScratch, 5);
            pesScratch.skipBits(4);
            long pts = (long) pesScratch.readBits(3) << 30;
            pesScratch.skipBits(1);
            pts |= (long) pesScratch.readBits(15) << 15;
            pesScratch.skipBits(1);
            pts |= pesScratch.readBits(15);
            pesScratch.skipBits(1);
            ptsUs = timestampAdjuster.adjustTsTimestamp(pts);
        }
        if (headerEndPos <= data.limit()) {
            data.setPosition(headerEndPos);
        }
        return ptsUs;
    }

    private void tryExtractAndForwardRpu(
        byte[] buffer, int length, long ptsUs, boolean isEndOfPes) {
        int offset = 0;
        while (offset + 4 < length) {
            if (buffer[offset] == 0x00 && buffer[offset + 1] == 0x00) {
                int startCodeLen = 0;
                if (buffer[offset + 2] == 0x01) {
                    startCodeLen = 3;
                } else if (buffer[offset + 2] == 0x00 && buffer[offset + 3] == 0x01) {
                    startCodeLen = 4;
                }
                if (startCodeLen > 0 && offset + startCodeLen < length) {
                    int nalHeader = buffer[offset + startCodeLen] & 0xFF;
                    int nalUnitType = (nalHeader >> 1) & 0x3F;
                    int nextStart = findNextStartCode(buffer, offset + startCodeLen, length);
                    if (nalUnitType == NAL_UNIT_TYPE_UNSPEC62) {
                        if (nextStart == length && !isEndOfPes) {
                            return;
                        }
                        int payloadLen = nextStart - (offset + startCodeLen);
                        byte[] rpuWithStartCode = new byte[4 + payloadLen];
                        rpuWithStartCode[0] = 0x00;
                        rpuWithStartCode[1] = 0x00;
                        rpuWithStartCode[2] = 0x00;
                        rpuWithStartCode[3] = 0x01;
                        System.arraycopy(buffer, offset + startCodeLen, rpuWithStartCode, 4, payloadLen);

                        if (detectedElType == DV_EL_UNKNOWN) {
                            rpuWithStartCode =
                                DvRpuConverter.convertP7RpuToP81AndDetectEl(
                                    rpuWithStartCode, convertToProfile8, elTypeScratch);
                            detectedElType = elTypeScratch[0];
                        } else if (convertToProfile8) {
                            rpuWithStartCode = DvRpuConverter.convertP7RpuToP81(rpuWithStartCode);
                        }

                        h265Reader.onDolbyVisionRpu(ptsUs, rpuWithStartCode, detectedElType);
                        rpuEmittedForCurrentPes = true;
                        return;
                    }
                    if (nextStart == length) {
                        return;
                    }
                    offset = nextStart;
                    continue;
                }
            }
            offset++;
        }
    }

    private static int findNextStartCode(byte[] buffer, int start, int limit) {
        for (int i = start; i + 2 < limit; i++) {
            if (buffer[i] == 0x00
                && buffer[i + 1] == 0x00
                && (buffer[i + 2] == 0x01
                || (i + 3 < limit && buffer[i + 2] == 0x00 && buffer[i + 3] == 0x01))) {
                return i;
            }
        }
        return limit;
    }
}
