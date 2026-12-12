// SPDX-License-Identifier: GPL-3.0-or-later

// Android's calendar events, in iOS's Calendar: the app (CalendarSync.java) writes each Android
// event that is new or changed as JSON to kDir/ID.json (written as .part, renamed when whole),
// and {"deleted":true} for one deleted on Android. This module looks there every kPeriod seconds
// and saves each to a calendar named "Android" in the local source (EventKit: EKEventStore,
// EKEvent, EKRecurrenceRule); never to the user's own calendars: until the Android calendar can
// be made, the files wait. kMap remembers which iOS event each ID became, so a changed one
// replaces the one it made before (the new one saved first, then the old one removed) and a
// deleted one removes it. Only events this module made are ever removed.
#include "hostd.h"

#include <string.h>

static const char kName[] = "calendar";
static NSString* const kDir = @"/private/var/idroid/calendar-in";
static NSString* const kMap = @"/private/var/idroid/calendar-map.plist";
static NSString* const kCalendarKey = @".calendar";  // the "Android" calendar's identifier, in kMap
static const double kPeriod = 5;

@interface NSObject (IDroidCalendar)
+ (id)eventWithEventStore:(id)store;
+ (id)calendarForEntityType:(NSInteger)type eventStore:(id)store;
+ (id)recurrenceEndWithEndDate:(NSDate*)date;
+ (id)recurrenceEndWithOccurrenceCount:(NSUInteger)count;
+ (id)dayOfWeek:(NSInteger)day;
- (id)initRecurrenceWithFrequency:(NSInteger)type interval:(NSInteger)interval end:(id)end;
- (id)initRecurrenceWithFrequency:(NSInteger)type interval:(NSInteger)interval daysOfTheWeek:(NSArray*)days
                   daysOfTheMonth:(NSArray*)monthDays monthsOfTheYear:(NSArray*)months weeksOfTheYear:(NSArray*)weeks
                    daysOfTheYear:(NSArray*)yearDays setPositions:(NSArray*)positions end:(id)end;
- (id)eventWithIdentifier:(NSString*)identifier;
- (id)calendarWithIdentifier:(NSString*)identifier;
- (NSArray*)sources;
- (NSInteger)sourceType;
- (BOOL)saveCalendar:(id)calendar commit:(BOOL)commit error:(id*)error;
- (BOOL)saveEvent:(id)event span:(NSInteger)span commit:(BOOL)commit error:(id*)error;
- (BOOL)removeEvent:(id)event span:(NSInteger)span commit:(BOOL)commit error:(id*)error;
- (NSString*)eventIdentifier;
- (NSString*)calendarIdentifier;
- (void)setSource:(id)source;
- (void)setCalendar:(id)calendar;
- (void)setStartDate:(NSDate*)date;
- (void)setEndDate:(NSDate*)date;
- (void)setAllDay:(BOOL)allDay;
- (void)setLocation:(NSString*)location;
- (void)setNotes:(NSString*)notes;
- (void)setTimeZone:(NSTimeZone*)zone;
- (void)addRecurrenceRule:(id)rule;
@end

static const NSInteger kEntityEvent = 0;    // EKEntityTypeEvent
static const NSInteger kSourceLocal = 0;    // EKSourceTypeLocal
static const NSInteger kSpanFuture = 1;     // EKSpanFutureEvents: the whole series from here

static NSObject* g_store;
static Class g_event, g_calendar, g_rule, g_end, g_day;
static bool g_tried;
static NSMutableDictionary* g_map;  // ID -> iOS event identifier
static NSObject* g_target;          // the calendar events go to

static NSObject* store(void) {
  if (g_store || g_tried) return g_store;
  g_tried = true;
  if (!idhost_framework(kName, "EventKit")) return nil;
  Class cls = NSClassFromString(@"EKEventStore");
  g_event = NSClassFromString(@"EKEvent");
  g_calendar = NSClassFromString(@"EKCalendar");
  g_rule = NSClassFromString(@"EKRecurrenceRule");
  g_end = NSClassFromString(@"EKRecurrenceEnd");
  g_day = NSClassFromString(@"EKRecurrenceDayOfWeek");
  if (!cls || !g_event || !g_calendar) {
    idhost_log(kName, "EventKit lacks EKEventStore, EKEvent or EKCalendar");
    return nil;
  }
  g_store = [[cls alloc] init];
  g_map = [NSMutableDictionary dictionaryWithContentsOfFile:kMap] ?: [NSMutableDictionary dictionary];
  return g_store;
}

static void save_map(void) { [g_map writeToFile:kMap atomically:YES]; }

static NSObject* target(void) {
  if (g_target) return g_target;
  NSString* known = g_map[kCalendarKey];
  if (known) g_target = [g_store calendarWithIdentifier:known];
  if (g_target) return g_target;
  NSObject* source = nil;
  for (NSObject* s in [g_store sources]) {
    if ([s sourceType] == kSourceLocal) {
      source = s;
      break;
    }
  }
  static bool said;
  if (source) {
    NSObject* cal = [g_calendar calendarForEntityType:kEntityEvent eventStore:g_store];
    [cal setValue:@"Android" forKey:@"title"];
    [cal setSource:source];
    id error = nil;
    if ([g_store saveCalendar:cal commit:YES error:&error]) {
      g_target = cal;
      g_map[kCalendarKey] = [cal calendarIdentifier];
      save_map();
      idhost_log(kName, "made the Android calendar");
      return g_target;
    }
    if (!said) idhost_log(kName, "cannot make the Android calendar: %s", error ? [[error description] UTF8String] : "no reason");
  } else if (!said) {
    idhost_log(kName, "no local calendar source");
  }
  said = true;
  return nil;  // tried again at the next look
}

static NSDate* day(NSString* ymd) {
  NSArray<NSString*>* p = [ymd componentsSeparatedByString:@"-"];
  if (p.count != 3) return nil;
  NSDateComponents* c = [[NSDateComponents alloc] init];
  c.year = p[0].integerValue;
  c.month = p[1].integerValue;
  c.day = p[2].integerValue;
  return [[NSCalendar currentCalendar] dateFromComponents:c];
}

static NSDate* ms(id v) {
  return [v isKindOfClass:[NSNumber class]] ? [NSDate dateWithTimeIntervalSince1970:[v doubleValue] / 1000.0] : nil;
}

static id rule(NSDictionary* r) {
  if (!g_rule || !g_end || ![r isKindOfClass:[NSDictionary class]]) return nil;
  NSInteger freq = [r[@"freq"] integerValue], interval = r[@"interval"] ? [r[@"interval"] integerValue] : 1;
  id end = nil;
  if (r[@"count"]) end = [g_end recurrenceEndWithOccurrenceCount:[r[@"count"] unsignedIntegerValue]];
  else if (r[@"until"]) end = [g_end recurrenceEndWithEndDate:ms(r[@"until"])];
  NSArray* days = r[@"days"];
  if (g_day && [days isKindOfClass:[NSArray class]] && days.count) {
    NSMutableArray* weekdays = [NSMutableArray array];
    for (NSNumber* d in days) {
      id w = [g_day dayOfWeek:d.integerValue];
      if (w) [weekdays addObject:w];
    }
    return [[g_rule alloc] initRecurrenceWithFrequency:freq interval:interval daysOfTheWeek:weekdays
                                        daysOfTheMonth:nil monthsOfTheYear:nil weeksOfTheYear:nil
                                         daysOfTheYear:nil setPositions:nil end:end];
  }
  return [[g_rule alloc] initRecurrenceWithFrequency:freq interval:interval end:end];
}

// Removes the iOS event `before` (one this module made, for `key`).
static bool remove_event(NSString* key, NSString* before) {
  NSObject* old = [g_store eventWithIdentifier:before];
  id error = nil;
  if (old && ![g_store removeEvent:old span:kSpanFuture commit:YES error:&error]) {
    idhost_log(kName, "cannot remove %s: %s", key.UTF8String, error ? [[error description] UTF8String] : "no reason");
    return false;
  }
  return true;
}

static bool remove_made(NSString* key) {
  NSString* before = g_map[key];
  if (!before) return true;
  if (!remove_event(key, before)) return false;
  [g_map removeObjectForKey:key];
  return true;
}

static void import(NSString* name) {
  NSString* path = [kDir stringByAppendingPathComponent:name];
  NSString* key = name.stringByDeletingPathExtension;
  NSData* data = [NSData dataWithContentsOfFile:path];
  NSDictionary* e = data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
  if (![e isKindOfClass:[NSDictionary class]]) {
    idhost_log(kName, "cannot read %s", name.UTF8String);
    [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
    return;
  }
  if ([e[@"deleted"] boolValue]) {
    if (!remove_made(key)) return;  // tried again at the next look
    save_map();
    [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
    idhost_log(kName, "removed %s", name.UTF8String);
    return;
  }
  NSObject* cal = target();
  if (!cal) {
    return;  // the Android calendar cannot be made yet: the file waits
  }
  bool allDay = [e[@"allDay"] boolValue];
  NSDate* start = allDay ? day(e[@"startDay"]) : ms(e[@"start"]);
  NSDate* end = allDay ? day(e[@"endDay"]) : ms(e[@"end"]);
  if (!start) {
    idhost_log(kName, "%s has no start", name.UTF8String);
    [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
    return;
  }
  if (!end || [end compare:start] == NSOrderedAscending) end = start;
  NSObject* ev = [g_event eventWithEventStore:g_store];
  [ev setCalendar:cal];
  [ev setValue:([e[@"title"] isKindOfClass:[NSString class]] ? e[@"title"] : @"") forKey:@"title"];
  [ev setAllDay:allDay];
  [ev setStartDate:start];
  [ev setEndDate:end];
  if (!allDay && [e[@"timeZone"] isKindOfClass:[NSString class]]) {
    NSTimeZone* tz = [NSTimeZone timeZoneWithName:e[@"timeZone"]];
    if (tz) [ev setTimeZone:tz];
  }
  if ([e[@"location"] isKindOfClass:[NSString class]]) [ev setLocation:e[@"location"]];
  if ([e[@"notes"] isKindOfClass:[NSString class]]) [ev setNotes:e[@"notes"]];
  id r = rule(e[@"repeat"]);
  if (r) [ev addRecurrenceRule:r];
  NSString* before = g_map[key];
  id error = nil;
  if (![g_store saveEvent:ev span:kSpanFuture commit:YES error:&error]) {
    // Leave the file and the event made before: the next look tries again (calaccessd may not
    // be up yet).
    idhost_log(kName, "cannot save %s: %s", name.UTF8String, error ? [[error description] UTF8String] : "no reason");
    return;
  }
  NSString* made = [ev eventIdentifier];
  if (made) g_map[key] = made;
  else [g_map removeObjectForKey:key];
  save_map();
  // The new one is saved: the one it replaces goes (left, and said, if EventKit refuses).
  if (before && ![before isEqualToString:made]) remove_event(key, before);
  [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
  idhost_log(kName, "%s %s", before ? "replaced" : "added", name.UTF8String);
}

static void look(void) {
  NSArray<NSString*>* names = [[NSFileManager defaultManager] contentsOfDirectoryAtPath:kDir error:nil];
  if (!names.count || !store()) return;
  int n = 0;
  for (NSString* name in names) {
    if (![name hasSuffix:@".json"] || [name hasPrefix:@"."]) continue;
    @autoreleasepool {
      import(name);
    }
    if (++n == 200) break;  // a long first import goes on at the next look
  }
}

static void start(dispatch_queue_t queue) {
  idhost_every(queue, kPeriod, ^{
    look();
  });
}

IDHOST_MODULE(calendar, start)
