// SPDX-License-Identifier: GPL-3.0-or-later

// Android's contacts, in iOS's Contacts: the app (ContactsSync.java) writes each Android
// contact that is new or changed as a vCard to kDir/KEY.vcf (KEY a hash of its Android lookup
// key; written as .part, renamed when whole). This module looks there every kPeriod seconds
// and saves each to iOS's contact store (Contacts.framework: CNContactVCardSerialization,
// CNSaveRequest). kMap remembers which iOS contact each KEY became, so a changed one
// replaces the one it made before. Only contacts this module made are ever replaced; nothing
// is deleted on either side when a contact is deleted on the other.
#include "hostd.h"

#include <stdio.h>
#include <string.h>

static const char kName[] = "contacts";
static NSString* const kDir = @"/private/var/idroid/contacts-in";
static NSString* const kMap = @"/private/var/idroid/contacts-map.plist";
static const double kPeriod = 5;

@interface NSObject (IDroidContacts)
+ (NSArray*)contactsWithData:(NSData*)data error:(id*)error;
- (id)unifiedContactWithIdentifier:(NSString*)identifier keysToFetch:(NSArray*)keys error:(id*)error;
- (void)deleteContact:(id)contact;
- (void)addContact:(id)contact toContainerWithIdentifier:(NSString*)identifier;
- (BOOL)executeSaveRequest:(id)request error:(id*)error;
- (NSString*)identifier;
@end

static NSObject* g_store;
static Class g_vcard, g_save;
static bool g_tried;
static NSMutableDictionary* g_map;  // KEY -> iOS identifier

static NSObject* store(void) {
  if (g_store || g_tried) return g_store;
  g_tried = true;
  if (!idhost_framework(kName, "Contacts")) return nil;
  Class cls = NSClassFromString(@"CNContactStore");
  g_vcard = NSClassFromString(@"CNContactVCardSerialization");
  g_save = NSClassFromString(@"CNSaveRequest");
  if (!cls || !g_vcard || !g_save) {
    idhost_log(kName, "Contacts lacks CNContactStore, CNContactVCardSerialization or CNSaveRequest");
    return nil;
  }
  g_store = [[cls alloc] init];
  g_map = [NSMutableDictionary dictionaryWithContentsOfFile:kMap] ?: [NSMutableDictionary dictionary];
  return g_store;
}

static void import(NSString* name) {
  NSString* path = [kDir stringByAppendingPathComponent:name];
  NSString* key = name.stringByDeletingPathExtension;
  NSData* data = [NSData dataWithContentsOfFile:path];
  id error = nil;
  NSArray* parsed = data ? [g_vcard contactsWithData:data error:&error] : nil;
  if (!parsed.count) {
    idhost_log(kName, "cannot read %s: %s", name.UTF8String, error ? [[error description] UTF8String] : "empty");
    [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
    return;
  }
  NSObject* contact = [parsed.firstObject mutableCopy];
  NSObject* save = [[g_save alloc] init];
  NSString* before = g_map[key];
  if (before) {
    NSObject* old = [g_store unifiedContactWithIdentifier:before keysToFetch:@[] error:nil];
    if (old) [save deleteContact:[old mutableCopy]];
  }
  [save addContact:contact toContainerWithIdentifier:nil];
  if (![g_store executeSaveRequest:save error:&error]) {
    // Leave the file: the next look tries again (contactsd may not be up yet).
    idhost_log(kName, "cannot save %s: %s", name.UTF8String, error ? [[error description] UTF8String] : "no reason");
    return;
  }
  g_map[key] = [contact identifier];
  [g_map writeToFile:kMap atomically:YES];
  [[NSFileManager defaultManager] removeItemAtPath:path error:nil];
  idhost_log(kName, "%s %s", before ? "replaced" : "added", name.UTF8String);
}

static void look(void) {
  NSArray<NSString*>* names = [[NSFileManager defaultManager] contentsOfDirectoryAtPath:kDir error:nil];
  if (!names.count || !store()) return;
  int n = 0;
  for (NSString* name in names) {
    if (![name hasSuffix:@".vcf"] || [name hasPrefix:@"."]) continue;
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

IDHOST_MODULE(contacts, start)
