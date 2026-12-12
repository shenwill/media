#include <android/log.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include "libdovi/rpu_parser.h"

#define DV_EL_UNKNOWN 0
#define DV_EL_MEL 1
#define DV_EL_FEL 2

static size_t find_annexb_prefix_len(const uint8_t *bytes, size_t len) {
  if (len >= 4 && bytes[0] == 0x00 && bytes[1] == 0x00 && bytes[2] == 0x00 && bytes[3] == 0x01) {
    return 4;
  }
  if (len >= 3 && bytes[0] == 0x00 && bytes[1] == 0x00 && bytes[2] == 0x01) {
    return 3;
  }
  return 0;
}

static jint detect_el_type_from_rpu(DoviRpuOpaque *rpu) {
  jint el_type = DV_EL_UNKNOWN;
  const DoviRpuDataHeader *header = dovi_rpu_get_header(rpu);
  if (header != NULL) {
    if (header->el_type != NULL) {
      if (strcmp(header->el_type, "FEL") == 0) {
        el_type = DV_EL_FEL;
      } else if (strcmp(header->el_type, "MEL") == 0) {
        el_type = DV_EL_MEL;
      }
    }
    dovi_rpu_free_header(header);
  }
  return el_type;
}

JNIEXPORT jint JNICALL
Java_androidx_media3_extractor_DvRpuConverter_nativeDetectP7ElType(
        JNIEnv *env, jclass clazz, jbyteArray annex_b_rpu_nal) {
  (void)clazz;
  if (annex_b_rpu_nal == NULL) {
    return DV_EL_UNKNOWN;
  }
  jsize len = (*env)->GetArrayLength(env, annex_b_rpu_nal);
  if (len <= 6) {
    return DV_EL_UNKNOWN;
  }

  jbyte *bytes = (*env)->GetByteArrayElements(env, annex_b_rpu_nal, NULL);
  if (bytes == NULL) {
    return DV_EL_UNKNOWN;
  }

  size_t prefix = find_annexb_prefix_len((const uint8_t *)bytes, (size_t)len);
  DoviRpuOpaque *rpu =
          dovi_parse_unspec62_nalu((const uint8_t *)bytes + prefix, (size_t)len - prefix);
  (*env)->ReleaseByteArrayElements(env, annex_b_rpu_nal, bytes, JNI_ABORT);

  if (rpu == NULL) {
    return DV_EL_UNKNOWN;
  }
  const char *err = dovi_rpu_get_error(rpu);
  if (err != NULL) {
    __android_log_print(
            ANDROID_LOG_WARN, "DV_EL_DIAG", "libdovi parse error: %s (len=%d)", err, (int)len);
    dovi_rpu_free(rpu);
    return DV_EL_UNKNOWN;
  }

  jint el_type = detect_el_type_from_rpu(rpu);
  dovi_rpu_free(rpu);
  return el_type;
}

JNIEXPORT jbyteArray JNICALL
Java_androidx_media3_extractor_DvRpuConverter_nativeConvertP7ToP81AndDetectEl(
        JNIEnv *env,
        jclass clazz,
        jbyteArray annex_b_rpu_nal,
        jboolean convert_to_p8,
        jintArray out_el_type) {
  (void)clazz;
  if (annex_b_rpu_nal == NULL) {
    return NULL;
  }
  jsize len = (*env)->GetArrayLength(env, annex_b_rpu_nal);
  if (len <= 6) {
    return annex_b_rpu_nal;
  }

  jbyte *bytes = (*env)->GetByteArrayElements(env, annex_b_rpu_nal, NULL);
  if (bytes == NULL) {
    return NULL;
  }

  size_t prefix = find_annexb_prefix_len((const uint8_t *)bytes, (size_t)len);
  DoviRpuOpaque *rpu =
          dovi_parse_unspec62_nalu((const uint8_t *)bytes + prefix, (size_t)len - prefix);
  (*env)->ReleaseByteArrayElements(env, annex_b_rpu_nal, bytes, JNI_ABORT);

  if (rpu == NULL) {
    return NULL;
  }
  const char *err = dovi_rpu_get_error(rpu);
  if (err != NULL) {
    __android_log_print(
            ANDROID_LOG_WARN, "DV_EL_DIAG", "libdovi parse error: %s (len=%d)", err, (int)len);
    dovi_rpu_free(rpu);
    return NULL;
  }

  jint el_type = detect_el_type_from_rpu(rpu);
  if (out_el_type != NULL && (*env)->GetArrayLength(env, out_el_type) > 0) {
    (*env)->SetIntArrayRegion(env, out_el_type, 0, 1, &el_type);
  }

  if (!convert_to_p8) {
    dovi_rpu_free(rpu);
    return annex_b_rpu_nal;
  }

  if (dovi_convert_rpu_with_mode(rpu, 2) < 0) {
    dovi_rpu_free(rpu);
    return NULL;
  }

  const DoviData *encoded = dovi_write_unspec62_nalu(rpu);
  if (encoded == NULL || encoded->data == NULL || encoded->len == 0) {
    if (encoded != NULL) {
      dovi_data_free(encoded);
    }
    dovi_rpu_free(rpu);
    return NULL;
  }

  size_t encoded_prefix = find_annexb_prefix_len(encoded->data, encoded->len);
  size_t add_prefix = (encoded_prefix == 0) ? 4 : 0;
  jsize total_len = (jsize)(add_prefix + encoded->len);

  jbyteArray result = (*env)->NewByteArray(env, total_len);
  if (result != NULL) {
    if (add_prefix == 4) {
      const jbyte start_code[4] = {0x00, 0x00, 0x00, 0x01};
      (*env)->SetByteArrayRegion(env, result, 0, 4, start_code);
    }
    (*env)->SetByteArrayRegion(
            env, result, (jsize)add_prefix, (jsize)encoded->len, (const jbyte *)encoded->data);
  }

  dovi_data_free(encoded);
  dovi_rpu_free(rpu);
  return result;
}

JNIEXPORT jbyteArray JNICALL
Java_androidx_media3_extractor_DvRpuConverter_nativeConvertP7ToP81(
        JNIEnv *env, jclass clazz, jbyteArray annex_b_rpu_nal) {
  return Java_androidx_media3_extractor_DvRpuConverter_nativeConvertP7ToP81AndDetectEl(
          env, clazz, annex_b_rpu_nal, JNI_TRUE, NULL);
}