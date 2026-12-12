// SPDX-License-Identifier: GPL-3.0-or-later

// Photos and videos from Android, into iOS's photo library: the app's "Add to iOS Photos"
// (PhotosInActivity) puts each into kDir (as NAME.part, renamed when whole); this module looks
// there every kPeriod seconds and adds each to the library through PhotoKit
// (PHAssetChangeRequest, as an app that saves a photo does), then removes it. One the library
// refuses goes to kDir/failed, said in the log, so that it is not tried forever.
//
// The other way (iOS's camera and screenshots into Android's gallery) needs nothing here: the
// app reads them from DCIM (PhotosOut.java).
#include "hostd.h"

#include <stdio.h>
#include <string.h>

static const char kName[] = "photos";
static NSString* const kDir = @"/private/var/idroid/photos-in";
static const double kPeriod = 3;

@interface NSObject (IDroidPhotoKit)
+ (id)sharedPhotoLibrary;
- (BOOL)performChangesAndWait:(void (^)(void))changes error:(id*)error;
+ (id)creationRequestForAssetFromImageAtFileURL:(NSURL*)url;
+ (id)creationRequestForAssetFromVideoAtFileURL:(NSURL*)url;
@end

static NSObject* g_library;
static Class g_request;
static bool g_tried;

static bool video(NSString* name) {
  NSString* ext = name.pathExtension.lowercaseString;
  return [ext isEqualToString:@"mov"] || [ext isEqualToString:@"mp4"] || [ext isEqualToString:@"m4v"] ||
         [ext isEqualToString:@"3gp"] || [ext isEqualToString:@"webm"];
}

static NSObject* library(void) {
  if (g_library || g_tried) return g_library;
  g_tried = true;
  if (!idhost_framework(kName, "Photos")) return nil;
  Class lib = NSClassFromString(@"PHPhotoLibrary");
  g_request = NSClassFromString(@"PHAssetChangeRequest");
  if (!lib || !g_request || ![lib respondsToSelector:@selector(sharedPhotoLibrary)] ||
      ![g_request respondsToSelector:@selector(creationRequestForAssetFromImageAtFileURL:)]) {
    idhost_log(kName, "Photos lacks PHPhotoLibrary or PHAssetChangeRequest as known");
    return nil;
  }
  g_library = [lib sharedPhotoLibrary];
  if (![g_library respondsToSelector:@selector(performChangesAndWait:error:)]) {
    idhost_log(kName, "PHPhotoLibrary has no performChangesAndWait:error:");
    g_library = nil;
  }
  return g_library;
}

static void look(void) {
  NSFileManager* fm = [NSFileManager defaultManager];
  NSArray<NSString*>* names = [fm contentsOfDirectoryAtPath:kDir error:nil];
  if (!names.count) return;
  for (NSString* name in names) {
    if ([name hasPrefix:@"."] || [name hasSuffix:@".part"] || [name isEqualToString:@"failed"]) continue;
    NSObject* lib = library();
    if (!lib) return;  // said once; the files wait for a firmware that has it
    NSString* path = [kDir stringByAppendingPathComponent:name];
    NSURL* url = [NSURL fileURLWithPath:path];
    bool is_video = video(name);
    id error = nil;
    BOOL ok = [lib performChangesAndWait:^{
      if (is_video) [g_request creationRequestForAssetFromVideoAtFileURL:url];
      else [g_request creationRequestForAssetFromImageAtFileURL:url];
    }
                                   error:&error];
    if (ok) {
      [fm removeItemAtPath:path error:nil];
      idhost_log(kName, "added %s", name.UTF8String);
    } else {
      NSString* failed = [kDir stringByAppendingPathComponent:@"failed"];
      [fm createDirectoryAtPath:failed withIntermediateDirectories:YES attributes:nil error:nil];
      [fm moveItemAtPath:path toPath:[failed stringByAppendingPathComponent:name] error:nil];
      idhost_log(kName, "refused %s: %s", name.UTF8String, error ? [[error description] UTF8String] : "no reason");
    }
  }
}

static void start(dispatch_queue_t queue) {
  idhost_every(queue, kPeriod, ^{
    look();
  });
}

IDHOST_MODULE(photos, start)
