// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang tests/host/CameraPreviewTest.m -framework Foundation -framework CoreMedia
//   -framework CoreVideo -framework Accelerate -framework VideoToolbox -o /tmp/preview && /tmp/preview
#import "../../guest/camera/preview-layer.m"
#include <assert.h>

// Stand in for the private helper. Only the second frame shares its predecessor's pool.
static int calls;
OSStatus BWCMSampleBufferCreateCopyWithNewPixelBuffer(
    CMSampleBufferRef sample, CVPixelBufferRef image, CMVideoFormatDescriptionRef *format,
    CMSampleBufferRef *copy) {
  assert((*format == NULL) == (calls != 1));
  if (!*format) assert(!CMVideoFormatDescriptionCreateForImageBuffer(NULL, image, format));
  assert(CMVideoFormatDescriptionMatchesImageBuffer(*format, image));
  calls++;
  return 0;
}

int main(void) {
  @autoreleasepool {
    IDroidPreviewConverter *converter = [IDroidPreviewConverter new];
    int widths[] = {1280, 1280, 3840, 1280};
    for (int i = 0; i < 4; i++) {
      CVPixelBufferRef image;
      int width = widths[i];
      assert(!CVPixelBufferCreate(NULL, width, width * 9 / 16,
                                  kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, NULL, &image));
      [converter copyPreview:NULL image:image];
      CVPixelBufferRelease(image);
    }
    assert(calls == 4);
    [converter release];
  }
}
