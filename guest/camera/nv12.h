// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <Accelerate/Accelerate.h>
#include <CoreVideo/CoreVideo.h>
#include <dispatch/dispatch.h>

// The caller locks the BGRA destination and supplies equally sized NV12 input.
static inline bool nv12_to_bgra(const vImage_Buffer planes[2], CVPixelBufferRef image,
                               const vImage_YpCbCrToARGBMatrix *coefficients, bool full) {
  static vImage_YpCbCrToARGB cached[4];
  static bool cachedOk[4];
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    const vImage_YpCbCrToARGBMatrix *mats[2] = {
        kvImage_YpCbCrToARGBMatrix_ITU_R_601_4,
        kvImage_YpCbCrToARGBMatrix_ITU_R_709_2,
    };
    for (int m = 0; m < 2; ++m) {
      for (int f = 0; f < 2; ++f) {
        vImage_YpCbCrPixelRange r = {f ? 0 : 16, 128, f ? 255 : 235, f ? 255 : 240, 255, 0, 255, 0};
        cachedOk[m * 2 + f] =
            vImageConvert_YpCbCrToARGB_GenerateConversion(
                mats[m], &r, &cached[m * 2 + f], kvImage420Yp8_CbCr8, kvImageARGB8888, 0) ==
            kvImageNoError;
      }
    }
  });
  const vImage_YpCbCrToARGB *infoPtr = NULL;
  vImage_YpCbCrToARGB fallbackInfo;
  int idx = -1;
  if (coefficients == kvImage_YpCbCrToARGBMatrix_ITU_R_601_4) idx = full ? 1 : 0;
  else if (coefficients == kvImage_YpCbCrToARGBMatrix_ITU_R_709_2) idx = full ? 3 : 2;
  if (idx >= 0 && cachedOk[idx]) {
    infoPtr = &cached[idx];
  } else {
    vImage_YpCbCrPixelRange range = {full ? 0 : 16, 128, full ? 255 : 235, full ? 255 : 240,
                                    255, 0, 255, 0};
    if (vImageConvert_YpCbCrToARGB_GenerateConversion(coefficients, &range, &fallbackInfo,
                                                      kvImage420Yp8_CbCr8, kvImageARGB8888, 0))
      return false;
    infoPtr = &fallbackInfo;
  }

  vImage_Buffer output = {CVPixelBufferGetBaseAddress(image), CVPixelBufferGetHeight(image),
                          CVPixelBufferGetWidth(image), CVPixelBufferGetBytesPerRow(image)};
  const uint8_t bgra[] = {3, 2, 1, 0};
  vImage_Error err = vImageConvert_420Yp8_CbCr8ToARGB8888(
      &planes[0], &planes[1], &output, infoPtr, bgra, 255, kvImageDoNotTile);
  return err == kvImageNoError;
}
