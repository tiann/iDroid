// SPDX-License-Identifier: GPL-3.0-or-later

// Links from Android, opened in iOS: the app ("Open in iOS", OpenInIosActivity) writes kFile
//   1 SEQ URL
// (SEQ the time it was asked, in milliseconds since 1970) and this module opens URL as a tap
// on a link would, with LaunchServices' LSApplicationWorkspace: http and https in Safari,
// another scheme in the app that has it. One refused (iOS was not up yet) is asked again until
// it is kStale seconds old, then dropped; one done is not done again (idhost_requests).
#include "hostd.h"

#include <stdio.h>
#include <string.h>

static const char kName[] = "openurl";
static const char kFile[] = "openurl";
static const long long kStale = 300;

@interface NSObject (IDroidWorkspace)
+ (id)defaultWorkspace;
- (BOOL)openSensitiveURL:(NSURL*)url withOptions:(NSDictionary*)options;
- (BOOL)openURL:(NSURL*)url;
@end

// Whether the link was opened; one refused (iOS still starting) is asked again.
static bool open_url(const char* url) {
  NSString* text = [NSString stringWithUTF8String:url];
  NSURL* u = text ? [NSURL URLWithString:text] : nil;
  if (!u) {
    idhost_log(kName, "not a URL: %s", url);
    return true;  // never will be
  }
  idhost_framework(kName, "MobileCoreServices");
  Class ws = NSClassFromString(@"LSApplicationWorkspace");
  NSObject* w = [ws respondsToSelector:@selector(defaultWorkspace)] ? [ws defaultWorkspace] : nil;
  BOOL ok = NO;
  const char* how = "no LSApplicationWorkspace";
  if ([w respondsToSelector:@selector(openSensitiveURL:withOptions:)]) {
    ok = [w openSensitiveURL:u withOptions:nil];
    how = "openSensitiveURL";
  }
  if (!ok && [w respondsToSelector:@selector(openURL:)]) {
    ok = [w openURL:u];
    how = "openURL";
  }
  idhost_log(kName, "%s %s: %s", how, url, ok ? "opened" : "refused");
  return ok;
}

static void start(dispatch_queue_t queue) {
  idhost_requests(queue, kName, kFile, kStale, ^bool(const char* url) {
    return open_url(url);
  });
}

IDHOST_MODULE(openurl, start)
