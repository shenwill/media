package androidx.media3.extractor;

import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaCodecList;
import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.UnstableApi;

@UnstableApi
public final class DvRpuConverter {

  private static final String TAG = "DvRpuConverter";
  private static final int DV_PROFILE_8 = CodecProfileLevel.DolbyVisionProfileDvheStn;

  private static volatile Boolean cachedConvertP7ToP8;
  private static final boolean NATIVE_LOADED;

  static {
    boolean loaded = false;
    try {
      System.loadLibrary("dovi");
      System.loadLibrary("dovi_jni");
      loaded = true;
      Log.i(TAG, "dovi_jni loaded; P7->P8.1 conversion enabled");
    } catch (UnsatisfiedLinkError e) {
      Log.w(TAG, "libdovi_jni not loaded; P7->P8.1 conversion disabled", e);
    }
    NATIVE_LOADED = loaded;
  }

  private DvRpuConverter() {}

  public static boolean shouldConvertP7ToP8() {
    if (!NATIVE_LOADED) {
      return false;
    }
    Boolean cached = cachedConvertP7ToP8;
    if (cached != null) {
      return cached;
    }
    boolean supportsP8 = false;
    for (MediaCodecInfo info :
        new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
      if (info.isEncoder()) {
        continue;
      }
      for (String type : info.getSupportedTypes()) {
        if (MimeTypes.VIDEO_DOLBY_VISION.equalsIgnoreCase(type)) {
          try {
            CodecCapabilities caps = info.getCapabilitiesForType(type);
            for (CodecProfileLevel pl : caps.profileLevels) {
              if (pl.profile == DV_PROFILE_8) {
                supportsP8 = true;
                break;
              }
            }
          } catch (IllegalArgumentException ignored) {
          }
        }
        if (supportsP8) {
          break;
        }
      }
      if (supportsP8) {
        break;
      }
    }
    cachedConvertP7ToP8 = supportsP8;
    return supportsP8;
  }

  @Nullable
  public static byte[] convertP7RpuToP81AndDetectEl(
      byte[] annexBRpuNal, boolean convertToProfile8, int[] outElType) {
    if (!NATIVE_LOADED || annexBRpuNal == null || annexBRpuNal.length <= 6) {
      return null;
    }
    byte[] converted =
        nativeConvertP7ToP81AndDetectEl(annexBRpuNal, convertToProfile8, outElType);
    if (converted == null) {
      Log.w(TAG, "Failed to convert/detect P7 RPU; dropping corrupt RPU NAL");
      return null;
    }
    return converted;
  }

  public static @DolbyVisionElTypeEntry.DvElType int detectP7ElType(byte[] annexBRpuNal) {
    if (!NATIVE_LOADED || annexBRpuNal == null || annexBRpuNal.length <= 6) {
      return DolbyVisionElTypeEntry.DV_EL_UNKNOWN;
    }
    return nativeDetectP7ElType(annexBRpuNal);
  }

  @Nullable
  public static byte[] convertP7RpuToP81(byte[] annexBRpuNal) {
    if (!NATIVE_LOADED || annexBRpuNal == null || annexBRpuNal.length <= 6) {
      return null;
    }
    byte[] converted = nativeConvertP7ToP81(annexBRpuNal);
    if (converted == null) {
      Log.w(TAG, "Failed to convert P7 RPU to P8.1; dropping corrupt RPU NAL");
      return null;
    }
    return converted;
  }

  private static native int nativeDetectP7ElType(byte[] annexBRpuNal);

  private static native byte[] nativeConvertP7ToP81AndDetectEl(
      byte[] annexBRpuNal, boolean convertToProfile8, int[] outElType);

  private static native byte[] nativeConvertP7ToP81(byte[] annexBRpuNal);
}
