// SPDX-License-Identifier: GPL-3.0-or-later

// IOSurface sizes are in pixels. Each element of a tiled plane can cover multiple pixels.
#import <Foundation/Foundation.h>
#import <IOSurface/IOSurfaceRef.h>
#import <CoreVideo/CVPixelBuffer.h>
#import <stdio.h>

int main(void) {
  @autoreleasepool {
    NSDictionary *plane = @{
      (id)kIOSurfacePlaneWidth: @35, (id)kIOSurfacePlaneHeight: @33,
      (id)kIOSurfacePlaneElementWidth: @16, (id)kIOSurfacePlaneElementHeight: @16,
      (id)kIOSurfacePlaneBytesPerElement: @2048
    };
    NSDictionary *description = @{
      (id)kIOSurfaceWidth: @35, (id)kIOSurfaceHeight: @33,
      (id)kIOSurfacePlaneInfo: @[plane]
    };
    IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)description);
    if (!surface) return 1;
    size_t stride = IOSurfaceGetBytesPerRowOfPlane(surface, 0);
    size_t allocation = IOSurfaceGetAllocSize(surface);
    size_t rows = 3, minimum = 3 * 2048;
    BOOL valid = stride == minimum && allocation >= rows * stride && allocation < rows * stride + 16384;
    CFRelease(surface);
    if (!valid) {
      printf("unexpected tiled surface stride %zu allocation %zu\n", stride, allocation);
      return 1;
    }
    NSDictionary *formats = @{@(kCVPixelFormatType_64RGBAHalf): @8,
                              @(kCVPixelFormatType_128RGBAFloat): @16,
                              @(kCVPixelFormatType_TwoComponent32Float): @8,
                              @(kCVPixelFormatType_OneComponent16Half): @2};
    for (NSNumber *format in formats) {
      NSDictionary *desc = @{(id)kIOSurfaceWidth: @64, (id)kIOSurfaceHeight: @32,
                             (id)kIOSurfacePixelFormat: format};
      surface = IOSurfaceCreate((__bridge CFDictionaryRef)desc);
      if (!surface) return 1;
      size_t bytes = [formats[format] unsignedLongValue];
      BOOL correct = IOSurfaceGetBytesPerElement(surface) == bytes &&
                     IOSurfaceGetBytesPerRow(surface) >= bytes * 64 &&
                     IOSurfaceGetAllocSize(surface) >= 32 * IOSurfaceGetBytesPerRow(surface);
      CFRelease(surface);
      if (!correct) { printf("unexpected pixel layout %08x\n", format.unsignedIntValue); return 1; }
    }
    // A decoder's plane allocation includes the rows before the visible image.
    // The second plane fits at its base, but not if its size is added to the pixel offset.
    NSDictionary *padded = @{
      (id)kIOSurfaceWidth: @852, (id)kIOSurfaceHeight: @480,
      (id)kIOSurfacePixelFormat: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
      (id)kIOSurfaceAllocSize: @0x107f00,
      (id)kIOSurfacePlaneInfo: @[
        @{@"IOSurfacePlaneBase": @0x200, @"IOSurfacePlaneOffset": @0x14200,
          @"IOSurfacePlaneSize": @0xaf880, @"IOSurfacePlaneBytesPerRow": @1152,
          @"IOSurfacePlaneWidth": @852, @"IOSurfacePlaneHeight": @480,
          @"IOSurfacePlaneBytesPerElement": @1},
        @{@"IOSurfacePlaneBase": @0xafc00, @"IOSurfacePlaneOffset": @0xb9a00,
          @"IOSurfacePlaneSize": @0x57c80, @"IOSurfacePlaneBytesPerRow": @1152,
          @"IOSurfacePlaneWidth": @426, @"IOSurfacePlaneHeight": @240,
          @"IOSurfacePlaneBytesPerElement": @2}
      ]
    };
    surface = IOSurfaceCreate((__bridge CFDictionaryRef)padded);
    if (!surface) { puts("padded surface refused"); return 1; }
    char *base = IOSurfaceGetBaseAddress(surface);
    valid = IOSurfaceGetPlaneCount(surface) == 2 &&
            IOSurfaceGetBaseAddressOfPlane(surface, 0) == base + 0x14200 &&
            IOSurfaceGetBaseAddressOfPlane(surface, 1) == base + 0xb9a00;
    CFRelease(surface);
    if (!valid) { puts("unexpected padded plane offsets"); return 1; }
    puts("done");
    return 0;
  }
}
