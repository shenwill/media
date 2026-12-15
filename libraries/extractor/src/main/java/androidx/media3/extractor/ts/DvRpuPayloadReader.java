package androidx.media3.extractor.ts;

import static androidx.media3.extractor.DolbyVisionElTypeEntry.DV_EL_UNKNOWN;

import androidx.media3.common.C;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.extractor.DolbyVisionElTypeEntry;
import androidx.media3.extractor.DvRpuConverter;
import androidx.media3.extractor.ExtractorOutput;

import java.util.Arrays;

final class DvRpuPayloadReader implements TsPayloadReader {

    private static final String TAG = "DvRpuPayloadReader";
    private static final int NAL_UNIT_TYPE_UNSPEC62 = 62;
    private static final int MAX_PES_HEADER_BYTES = 32;

    private final H265Reader h265Reader;
    private final boolean convertToProfile8;
    private final ParsableBitArray pesScratch = new ParsableBitArray(new byte[MAX_PES_HEADER_BYTES]);
    private final byte[] pesHeaderBuffer = new byte[MAX_PES_HEADER_BYTES];
    private int pesHeaderBytesCollected;
    private boolean parsingPesHeader;
    private final int[] elTypeScratch = new int[1];
    private TimestampAdjuster timestampAdjuster;
    private byte[] rpuBuffer = new byte[4096];
    private int rpuLength;
    private int zeroRunCount;
    private boolean collectingRpu;
    private boolean awaitingRpuSecondHeaderByte;
    private boolean awaitingRpuHeaderSplitAcrossPackets;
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
        resetPesState();
    }

    private void resetPesState() {
        rpuLength = 0;
        zeroRunCount = 0;
        collectingRpu = false;
        awaitingRpuSecondHeaderByte = false;
        awaitingRpuHeaderSplitAcrossPackets = false;
        pesHeaderBytesCollected = 0;
        parsingPesHeader = false;
        currentPtsUs = C.TIME_UNSET;
        rpuEmittedForCurrentPes = false;
    }

    public void flush() {
        if (!rpuEmittedForCurrentPes
            && collectingRpu
            && rpuLength > 6
            && currentPtsUs != C.TIME_UNSET) {
            emitCollectedRpu(rpuBuffer, rpuLength, currentPtsUs);
        }
        resetPesState();
    }

    @Override
    public void consume(ParsableByteArray data, @Flags int flags) {
        if ((flags & FLAG_PAYLOAD_UNIT_START_INDICATOR) != 0) {
            flush();
            parsingPesHeader = true;
            pesHeaderBytesCollected = 0;
        }

        if (parsingPesHeader) {
            if (!accumulateAndParsePesHeader(data)) {
                return;
            }
            parsingPesHeader = false;
        }

        if (currentPtsUs == C.TIME_UNSET || rpuEmittedForCurrentPes) {
            data.skipBytes(data.bytesLeft());
            return;
        }

        byte[] bytes = data.getData();
        int pos = data.getPosition();
        int limit = data.limit();

        while (pos < limit) {
            int b = bytes[pos++] & 0xFF;

            if (awaitingRpuSecondHeaderByte) {
                awaitingRpuSecondHeaderByte = false;
                if (b == 0x01) {
                    collectingRpu = true;
                    rpuLength = 0;
                    appendRpuByte((byte) 0x00);
                    appendRpuByte((byte) 0x00);
                    appendRpuByte((byte) 0x00);
                    appendRpuByte((byte) 0x01);
                    appendRpuByte((byte) 0x7C);
                    appendRpuByte((byte) 0x01);
                    zeroRunCount = 0;
                    continue;
                } else {
                    zeroRunCount = (b == 0x00) ? 1 : 0;
                    continue;
                }
            }

            if (collectingRpu) {
                if (zeroRunCount >= 2 && b == 0x01) {
                    int trimZeros = Math.min(zeroRunCount, rpuLength);
                    int validLength = rpuLength - trimZeros;
                    if (validLength > 6) {
                        emitCollectedRpu(rpuBuffer, validLength, currentPtsUs);
                    }
                    collectingRpu = false;
                    rpuLength = 0;
                    zeroRunCount = 0;
                    return;
                }
                appendRpuByte((byte) b);
                if (b == 0x00) {
                    zeroRunCount++;
                } else {
                    zeroRunCount = 0;
                }
            } else {
                if (b == 0x00) {
                    zeroRunCount++;
                } else if (b == 0x01 && zeroRunCount >= 2) {
                    zeroRunCount = 0;
                    if (pos < limit) {
                        int nalHeader = bytes[pos] & 0xFF;
                        int nalUnitType = (nalHeader >> 1) & 0x3F;
                        if (nalUnitType == NAL_UNIT_TYPE_UNSPEC62) {
                            pos++;
                            awaitingRpuSecondHeaderByte = true;
                        }
                    } else {
                        awaitingRpuHeaderSplitAcrossPackets = true;
                    }
                } else if (awaitingRpuHeaderSplitAcrossPackets) {
                    awaitingRpuHeaderSplitAcrossPackets = false;
                    int nalUnitType = (b >> 1) & 0x3F;
                    if (nalUnitType == NAL_UNIT_TYPE_UNSPEC62) {
                        awaitingRpuSecondHeaderByte = true;
                    } else {
                        zeroRunCount = (b == 0x00) ? 1 : 0;
                    }
                } else {
                    zeroRunCount = 0;
                }
            }
        }
        data.setPosition(limit);
    }

    private void appendRpuByte(byte b) {
        if (rpuLength >= rpuBuffer.length) {
            rpuBuffer = Arrays.copyOf(rpuBuffer, rpuBuffer.length * 2);
        }
        rpuBuffer[rpuLength++] = b;
    }

    private void emitCollectedRpu(byte[] rawRpuWithStartCode, int length, long ptsUs) {
        byte[] exactRpu = Arrays.copyOf(rawRpuWithStartCode, length);
        byte[] convertedRpu;

        if (detectedElType == DV_EL_UNKNOWN) {
            convertedRpu =
                DvRpuConverter.convertP7RpuToP81AndDetectEl(
                    exactRpu, convertToProfile8, elTypeScratch);
            if (convertedRpu != null) {
                detectedElType = elTypeScratch[0];
            }
        } else if (convertToProfile8) {
            convertedRpu = DvRpuConverter.convertP7RpuToP81(exactRpu);
        } else {
            convertedRpu = exactRpu;
        }

        if (convertedRpu != null) {
            h265Reader.onDolbyVisionRpu(ptsUs, convertedRpu, detectedElType);
            rpuEmittedForCurrentPes = true;
        } else {
            Log.w(TAG, "Dropped invalid/unconvertible RPU NAL at ptsUs=" + ptsUs + ", len=" + length);
        }
    }

    /**
     * Accumulates PES header bytes even if a long TS adaptation field splits the 14-byte PES
     * header across two 188-byte TS packets.
     */
    private boolean accumulateAndParsePesHeader(ParsableByteArray data) {
        while (pesHeaderBytesCollected < 9 && data.bytesLeft() > 0) {
            pesHeaderBuffer[pesHeaderBytesCollected++] = (byte) data.readUnsignedByte();
        }
        if (pesHeaderBytesCollected < 9) {
            return false;
        }

        int startCodePrefix =
            ((pesHeaderBuffer[0] & 0xFF) << 16)
                | ((pesHeaderBuffer[1] & 0xFF) << 8)
                | (pesHeaderBuffer[2] & 0xFF);
        if (startCodePrefix != 0x000001) {
            Log.w(TAG, "Invalid PES start code on DV EL PID: 0x" + Integer.toHexString(startCodePrefix));
            currentPtsUs = C.TIME_UNSET;
            data.skipBytes(data.bytesLeft());
            return true;
        }

        int headerDataLength = pesHeaderBuffer[8] & 0xFF;
        int totalHeaderLength = Math.min(9 + headerDataLength, MAX_PES_HEADER_BYTES);
        while (pesHeaderBytesCollected < totalHeaderLength && data.bytesLeft() > 0) {
            pesHeaderBuffer[pesHeaderBytesCollected++] = (byte) data.readUnsignedByte();
        }
        if (pesHeaderBytesCollected < totalHeaderLength) {
            return false;
        }

        int skipExtra = (9 + headerDataLength) - pesHeaderBytesCollected;
        if (skipExtra > 0) {
            if (data.bytesLeft() < skipExtra) {
                return false;
            }
            data.skipBytes(skipExtra);
        }

        pesScratch.reset(pesHeaderBuffer, pesHeaderBytesCollected);
        pesScratch.skipBits(48); // start_code_prefix (24) + stream_id (8) + pes_packet_length (16)
        pesScratch.skipBits(8); // '10' + scrambling + priority + alignment + copyright + original
        int ptsDtsFlags = pesScratch.readBits(2);
        pesScratch.skipBits(6); // remaining flags
        pesScratch.skipBits(8); // pes_header_data_length

        if ((ptsDtsFlags & 0x02) != 0 && headerDataLength >= 5) {
            pesScratch.skipBits(4);
            long pts = (long) pesScratch.readBits(3) << 30;
            pesScratch.skipBits(1);
            pts |= (long) pesScratch.readBits(15) << 15;
            pesScratch.skipBits(1);
            pts |= pesScratch.readBits(15);
            pesScratch.skipBits(1);
            currentPtsUs = timestampAdjuster.adjustTsTimestamp(pts);
        } else {
            currentPtsUs = C.TIME_UNSET;
        }
        return true;
    }
}
