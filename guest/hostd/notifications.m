// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's notifications, in Android's notification shade. BulletinBoard, in SpringBoard, hands
// every notification iOS shows (an alarm, a timer, a reminder, an app's local notification)
// to its observers; this module is one (BBObserver) and writes the last kKeep it got to
// kFile, one a line, the newest last:
//   1 TAB SEQ TAB post|remove TAB ID TAB SECTION TAB APP TAB TITLE TAB SUBTITLE TAB MESSAGE
// SEQ grows with each (across the daemon's runs too), ID is the bulletin's, SECTION the bundle
// ID of the app it is from and APP that app's name. In the texts a tab is a space, a line
// break "\n" and a backslash "\\". The app (Notifications.java) posts what is new to it.
//
// No push: there is no Apple ID nor APNs here, only what iOS makes on the phone itself.
// BulletinBoard's observer interface is private and changed over the years; what this
// firmware lacks of it is said in the log.
#include "hostd.h"

#include <objc/runtime.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static const char kName[] = "notifications";
static const char kFile[] = "notifications";
enum { kKeep = 16 };

@interface NSObject (IDroidBulletinBoard)
- (instancetype)initWithQueue:(dispatch_queue_t)queue;
- (instancetype)initWithQueue:(dispatch_queue_t)queue forGateway:(NSString*)gateway priority:(unsigned long long)priority;
- (void)setDelegate:(id)delegate;
- (void)setObserverFeed:(unsigned long long)feed;
- (void)observeFeed:(unsigned long long)feed;
- (NSString*)bulletinID;
- (NSString*)sectionID;
- (NSString*)title;
- (NSString*)subtitle;
- (NSString*)message;
+ (id)applicationProxyForIdentifier:(NSString*)identifier;
- (NSString*)localizedName;
@end

@interface IDNotificationObserver : NSObject
@end

static NSObject* g_observer;
static IDNotificationObserver* g_delegate;
static char* g_lines[kKeep];  // the last kKeep lines, oldest first
static int g_count;
static long long g_seq;
static dispatch_queue_t g_queue;

// `s` as a field: no tabs, line breaks as "\n".
static void field(NSString* s, char* out, size_t size) {
  const char* in = [s isKindOfClass:[NSString class]] ? s.UTF8String : "";
  size_t n = 0;
  for (; in && *in && n + 3 < size; ++in) {
    char c = *in;
    if (c == '\t') {
      out[n++] = ' ';
    } else if (c == '\n' || c == '\\') {
      out[n++] = '\\';
      out[n++] = c == '\n' ? 'n' : '\\';
    } else if (c != '\r') {
      out[n++] = c;
    }
  }
  out[n] = 0;
}

static NSString* app_name(NSString* section) {
  static bool looked;
  static Class proxy;
  if (!looked) {
    looked = true;
    idhost_framework(kName, "MobileCoreServices");
    proxy = NSClassFromString(@"LSApplicationProxy");
  }
  if (!proxy || ![section isKindOfClass:[NSString class]] ||
      ![proxy respondsToSelector:@selector(applicationProxyForIdentifier:)])
    return section;
  NSObject* app = [proxy applicationProxyForIdentifier:section];
  NSString* name = [app respondsToSelector:@selector(localizedName)] ? [app localizedName] : nil;
  return name.length ? name : section;
}

static NSString* string_of(NSObject* bulletin, SEL sel) {
  if (![bulletin respondsToSelector:sel]) return nil;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Warc-performSelector-leaks"
  id v = [bulletin performSelector:sel];  // a getter: nothing to release
#pragma clang diagnostic pop
  return [v isKindOfClass:[NSString class]] ? v : nil;
}

static void publish(const char* action, NSObject* bulletin) {
  char id_[256], section[256], app[256], title[512], subtitle[512], message[2048];
  NSString* sec = string_of(bulletin, @selector(sectionID));
  field(string_of(bulletin, @selector(bulletinID)), id_, sizeof id_);
  field(sec, section, sizeof section);
  field(app_name(sec), app, sizeof app);
  field(string_of(bulletin, @selector(title)), title, sizeof title);
  field(string_of(bulletin, @selector(subtitle)), subtitle, sizeof subtitle);
  field(string_of(bulletin, @selector(message)), message, sizeof message);
  if (!*id_) return;
  char* line = NULL;
  // SEQ is the time of the post in ms (or one more than the last). It was the daemon's start
  // time plus one a post, and the app, with none handled yet, drops what is older than ten
  // minutes: a daemon up longer than that had every post dropped as old.
  long long now = (long long)time(NULL) * 1000;
  g_seq = now > g_seq ? now : g_seq + 1;
  if (asprintf(&line, "1\t%lld\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n", g_seq, action, id_, section, app, title, subtitle,
               message) < 0)
    return;
  if (g_count == kKeep) {
    free(g_lines[0]);
    memmove(g_lines, g_lines + 1, sizeof *g_lines * (kKeep - 1));
    --g_count;
  }
  g_lines[g_count++] = line;
  size_t total = 1;
  for (int i = 0; i < g_count; ++i) total += strlen(g_lines[i]);
  char* all = malloc(total);
  if (!all) return;
  all[0] = 0;
  for (int i = 0; i < g_count; ++i) strcat(all, g_lines[i]);
  if (!idhost_write(kFile, all)) idhost_log(kName, "cannot write %s", kFile);
  free(all);
  idhost_log(kName, "%s %s from %s", action, id_, section);
}

@implementation IDNotificationObserver
// The forms BBObserverDelegate has had: each says the bulletin, the newer ones more.
// The gateway form waits for the reply: whether this observer played the alert's lights and
// sounds. Before, it never came, and BulletinBoard held every later bulletin for it (one post a
// run in the log, the timer's alert never). NO: SpringBoard plays them as it would.
- (void)observer:(id)observer addBulletin:(id)bulletin forFeed:(unsigned long long)feed playLightsAndSirens:(BOOL)play withReply:(void (^)(BOOL))reply {
  publish("post", bulletin);
  if (reply) reply(NO);
}
- (void)observer:(id)observer addBulletin:(id)bulletin forFeed:(unsigned long long)feed playLightsAndSirens:(BOOL)play {
  publish("post", bulletin);
}
- (void)observer:(id)observer addBulletin:(id)bulletin forFeed:(unsigned long long)feed {
  publish("post", bulletin);
}
- (void)observer:(id)observer modifyBulletin:(id)bulletin forFeed:(unsigned long long)feed {
  publish("post", bulletin);
}
- (void)observer:(id)observer modifyBulletin:(id)bulletin {
  publish("post", bulletin);
}
- (void)observer:(id)observer removeBulletin:(id)bulletin forFeed:(unsigned long long)feed {
  publish("remove", bulletin);
}
- (void)observer:(id)observer removeBulletin:(id)bulletin {
  publish("remove", bulletin);
}
@end

static void observe(void) {
  if (!idhost_framework(kName, "BulletinBoard")) return;
  Class cls = NSClassFromString(@"BBObserver");
  if (!cls) {
    idhost_log(kName, "BulletinBoard has no BBObserver");
    return;
  }
  g_delegate = [[IDNotificationObserver alloc] init];
  const unsigned long long kAllFeeds = 0xffff;
  // A plain observer first: a gateway (CarPlay's, a watch's) is one BulletinBoard asks, in
  // turn, whether it alerts, and waits for.
  if ([cls instancesRespondToSelector:@selector(initWithQueue:)]) {
    g_observer = [[cls alloc] initWithQueue:g_queue];
  } else if ([cls instancesRespondToSelector:@selector(initWithQueue:forGateway:priority:)]) {
    g_observer = [[cls alloc] initWithQueue:g_queue forGateway:@"dev.idroid.hostd" priority:0];
  } else {
    idhost_log(kName, "BBObserver has no initializer this module knows");
    return;
  }
  if (![g_observer respondsToSelector:@selector(setDelegate:)]) {
    idhost_log(kName, "BBObserver has no setDelegate:");
    g_observer = nil;
    return;
  }
  [g_observer setDelegate:g_delegate];
  if ([g_observer respondsToSelector:@selector(setObserverFeed:)]) [g_observer setObserverFeed:kAllFeeds];
  else if ([g_observer respondsToSelector:@selector(observeFeed:)]) [g_observer observeFeed:kAllFeeds];
  else idhost_log(kName, "BBObserver has neither setObserverFeed: nor observeFeed:");
  idhost_log(kName, "observing BulletinBoard (%s)", class_getName(object_getClass(g_observer)));
}

static void start(dispatch_queue_t queue) {
  g_queue = queue;
  g_seq = (long long)time(NULL) * 1000;
  // BulletinBoard is SpringBoard's: at boot, give it time to come up.
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_SEC), queue, ^{
    @autoreleasepool {
      observe();
    }
  });
}

IDHOST_MODULE(notifications, start)
