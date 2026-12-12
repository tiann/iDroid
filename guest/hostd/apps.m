// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's apps, as shortcuts on Android's home screen. Every kPeriod seconds this module asks
// LaunchServices (LSApplicationWorkspace) for the apps the Home Screen shows, writes kFile when
// the list changed:
//   1 TAB BUNDLE-ID TAB NAME        (one line an app, by name)
// and each app's icon, once, as kIconDir/BUNDLE-ID.png (UIKit's icon for the bundle, 180 px).
// The app (IosApps.java) lists them and pins shortcuts; a shortcut writes kLaunchFile
//   1 SEQ BUNDLE-ID
// (SEQ the time it was asked, ms since 1970) and this module opens that app
// (openApplicationWithBundleID:). One refused is asked again until it is kStale seconds old
// (idhost_requests), and one done is not done again.
#include "hostd.h"

#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>

static const char kName[] = "apps";
static const char kFile[] = "apps";
static const char kLaunchFile[] = "apps-launch";
static NSString* const kIconDir = @"/private/var/idroid/app-icons";
static const double kPeriod = 60;
static const long long kStale = 300;

@interface NSObject (IDroidApps)
+ (id)defaultWorkspace;
- (NSArray*)allInstalledApplications;
- (NSArray*)allApplications;
- (BOOL)openApplicationWithBundleID:(NSString*)bundle;
- (NSString*)applicationIdentifier;
- (NSString*)localizedName;
- (NSString*)applicationType;
- (NSArray*)appTags;
- (BOOL)isLaunchProhibited;
+ (id)_applicationIconImageForBundleIdentifier:(NSString*)bundle format:(int)format scale:(double)scale;
@end

static NSObject* g_workspace;
static NSString* g_last;
static NSData* (*g_png)(id image);

static NSObject* workspace(void) {
  if (g_workspace) return g_workspace;
  idhost_framework(kName, "MobileCoreServices");
  Class ws = NSClassFromString(@"LSApplicationWorkspace");
  if ([ws respondsToSelector:@selector(defaultWorkspace)]) g_workspace = [ws defaultWorkspace];
  if (!g_workspace) idhost_log(kName, "no LSApplicationWorkspace");
  return g_workspace;
}

// Whether the Home Screen shows the app: user apps, and system apps not tagged hidden.
static bool shown(NSObject* app) {
  if ([app respondsToSelector:@selector(isLaunchProhibited)] && [app isLaunchProhibited]) return false;
  NSArray* tags = [app respondsToSelector:@selector(appTags)] ? [app appTags] : nil;
  if ([tags containsObject:@"hidden"]) return false;
  NSString* type = [app respondsToSelector:@selector(applicationType)] ? [app applicationType] : nil;
  return [type isEqualToString:@"User"] || [type isEqualToString:@"System"];
}

static NSString* clean(NSString* s) {
  if (![s isKindOfClass:[NSString class]]) return @"";
  s = [s stringByReplacingOccurrencesOfString:@"\t" withString:@" "];
  return [s stringByReplacingOccurrencesOfString:@"\n" withString:@" "];
}

// Icons come from UIKit in a process without a UI: should making one end the daemon, the
// marker kIconTrying is still there at the next start, and icons are not made again
// (kIconOff), so the other modules keep running.
static NSString* const kIconTrying = @"/private/var/idroid/app-icons/.trying";
static NSString* const kIconOff = @"/private/var/idroid/app-icons/.off";
static bool g_icons_off;

static void write_icon(NSString* bundle) {
  if (g_icons_off) return;
  NSString* path = [kIconDir stringByAppendingPathComponent:[bundle stringByAppendingString:@".png"]];
  NSFileManager* fm = [NSFileManager defaultManager];
  if ([fm fileExistsAtPath:path]) return;
  static bool tried;
  if (!tried) {
    tried = true;
    if ([fm fileExistsAtPath:kIconOff] || [fm fileExistsAtPath:kIconTrying]) {
      [fm moveItemAtPath:kIconTrying toPath:kIconOff error:nil];
      idhost_log(kName, "icons are off (making one ended the daemon before)");
      g_icons_off = true;
      return;
    }
    if (idhost_framework(kName, "UIKit")) g_png = (NSData * (*)(id)) dlsym(RTLD_DEFAULT, "UIImagePNGRepresentation");
  }
  Class image = NSClassFromString(@"UIImage");
  if (!g_png || ![image respondsToSelector:@selector(_applicationIconImageForBundleIdentifier:format:scale:)]) return;
  [@"" writeToFile:kIconTrying atomically:NO encoding:NSUTF8StringEncoding error:nil];
  id icon = [image _applicationIconImageForBundleIdentifier:bundle format:2 scale:3.0];
  NSData* png = icon ? g_png(icon) : nil;
  [fm removeItemAtPath:kIconTrying error:nil];
  if (png.length) [png writeToFile:path atomically:YES];
}

static void look(void) {
  NSObject* w = workspace();
  if (!w) return;
  NSArray* all = [w respondsToSelector:@selector(allInstalledApplications)] ? [w allInstalledApplications]
                 : [w respondsToSelector:@selector(allApplications)]        ? [w allApplications]
                                                                            : nil;
  if (!all.count) return;
  NSMutableArray* rows = [NSMutableArray array];
  mkdir(kIconDir.fileSystemRepresentation, 0755);
  for (NSObject* app in all) {
    if (![app respondsToSelector:@selector(applicationIdentifier)] || !shown(app)) continue;
    NSString* bundle = [app applicationIdentifier];
    if (!bundle.length) continue;
    NSString* name = [app respondsToSelector:@selector(localizedName)] ? [app localizedName] : bundle;
    [rows addObject:[NSString stringWithFormat:@"1\t%@\t%@", clean(bundle), clean(name.length ? name : bundle)]];
    @autoreleasepool {
      write_icon(bundle);
    }
  }
  [rows sortUsingComparator:^NSComparisonResult(NSString* a, NSString* b) {
    NSString* na = [a componentsSeparatedByString:@"\t"].lastObject;
    NSString* nb = [b componentsSeparatedByString:@"\t"].lastObject;
    return [na localizedCaseInsensitiveCompare:nb];
  }];
  NSString* text = [[rows componentsJoinedByString:@"\n"] stringByAppendingString:@"\n"];
  if (g_last && [g_last isEqualToString:text]) return;
  if (idhost_write(kFile, text.UTF8String)) {
    g_last = text;
    idhost_log(kName, "%lu apps", (unsigned long)rows.count);
  }
}

// Whether the app was opened; one refused (SpringBoard still starting) is asked again.
static bool launch(const char* bundle) {
  NSObject* w = workspace();
  BOOL ok = [w respondsToSelector:@selector(openApplicationWithBundleID:)] &&
            [w openApplicationWithBundleID:[NSString stringWithUTF8String:bundle]];
  idhost_log(kName, "open %s: %s", bundle, ok ? "opened" : "refused");
  return ok;
}

static void start(dispatch_queue_t queue) {
  idhost_requests(queue, kName, kLaunchFile, kStale, ^bool(const char* bundle) {
    return launch(bundle);
  });
  idhost_every(queue, kPeriod, ^{
    @autoreleasepool {
      look();
    }
  });
}

IDHOST_MODULE(apps, start)
