// SPDX-License-Identifier: GPL-3.0-or-later

// The motion sensors' events as the firmware makes them: their type numbers and the bytes
// of their data (what ikernel puts in a sensor's event queue), and those bytes read back
// through the path the event system reads a queue with.
#include <CoreFoundation/CoreFoundation.h>
#include <stdio.h>
#include <string.h>

typedef struct __IOHIDEvent* IOHIDEventRef;
IOHIDEventRef IOHIDEventCreateAccelerometerEvent(CFAllocatorRef, uint64_t, double, double, double, uint32_t);
IOHIDEventRef IOHIDEventCreateGyroEvent(CFAllocatorRef, uint64_t, double, double, double, uint32_t);
IOHIDEventRef IOHIDEventCreateCompassEvent(CFAllocatorRef, uint64_t, double, double, double, uint32_t);
IOHIDEventRef IOHIDEventCreateWithBytesInternal(CFAllocatorRef, const uint8_t*, CFIndex);
CFDataRef IOHIDEventCreateData(CFAllocatorRef, IOHIDEventRef);
uint32_t IOHIDEventGetType(IOHIDEventRef);
double IOHIDEventGetFloatValue(IOHIDEventRef, uint32_t);
uint64_t IOHIDEventGetTimeStamp(IOHIDEventRef);

typedef IOHIDEventRef (*Make)(CFAllocatorRef, uint64_t, double, double, double, uint32_t);

static int check(const char* name, Make make) {
  IOHIDEventRef e = make(NULL, 1234, 0.25, -0.5, -1.0, 0);
  const uint32_t type = IOHIDEventGetType(e);
  CFDataRef d = IOHIDEventCreateData(NULL, e);
  const uint8_t* b = CFDataGetBytePtr(d);
  printf("%s: type %u, %ld bytes:", name, type, CFDataGetLength(d));
  for (CFIndex i = 0; i < CFDataGetLength(d); ++i) printf("%s%02x", i % 4 ? "" : " ", b[i]);
  printf("\n");

  // What ikernel enqueues: the queue's 28-byte header, then the event's data as laid out
  // here (size, type, options, depth; x, y, z in 16.16; motion type, subtype, sequence).
  struct {
    uint64_t timestamp, sender;
    uint32_t options, attribute_length, event_count;
    uint32_t size, type, options2;
    uint8_t depth, reserved[3];
    int32_t x, y, z;
    uint32_t motion_type, motion_subtype, sequence;
  } __attribute__((packed)) q;
  memset(&q, 0, sizeof q);
  q.timestamp = 5678;
  q.event_count = 1;
  q.size = 40;
  q.type = type;
  q.x = 0x4000;    // 0.25
  q.y = -0x8000;   // -0.5
  q.z = -0x10000;  // -1
  q.sequence = 7;
  IOHIDEventRef r = IOHIDEventCreateWithBytesInternal(NULL, (const uint8_t*)&q, sizeof q);
  if (!r) {
    printf("%s: queue bytes: no event\n", name);
    return 1;
  }
  const uint32_t f = type << 16;
  const double x = IOHIDEventGetFloatValue(r, f), y = IOHIDEventGetFloatValue(r, f | 1),
               z = IOHIDEventGetFloatValue(r, f | 2);
  printf("%s: queue bytes: type %u time %llu x %.3f y %.3f z %.3f\n", name, IOHIDEventGetType(r),
         (unsigned long long)IOHIDEventGetTimeStamp(r), x, y, z);
  return IOHIDEventGetType(r) != type || x != 0.25 || y != -0.5 || z != -1.0;
}

int main(void) {
  int bad = check("accelerometer", IOHIDEventCreateAccelerometerEvent);
  bad |= check("gyro", IOHIDEventCreateGyroEvent);
  bad |= check("compass", IOHIDEventCreateCompassEvent);
  if (!bad) printf("done\n");
  return bad;
}
