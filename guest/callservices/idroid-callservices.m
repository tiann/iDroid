// SPDX-License-Identifier: GPL-3.0-or-later

// Diagnostic CallKit endpoint for iDroid.  The real callservicesd protocol is private and
// changes between iOS releases.  This process deliberately records the XPC request shape to
// /private/var/logs/idroid-callservices.log and returns an explicit unsupported reply until
// a captured 27.2.1 request has been decoded.  It must never claim that a carrier action
// succeeded before Android Telecom confirms it.
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>
#include <xpc/xpc.h>

// xpc_connection_create_mach_service is unavailable in the public iOS SDK header;
// bind directly to the exported libxpc symbol, matching guest/dns/idroid-dns.c.
extern XPC_RETURNS_RETAINED xpc_connection_t mach_listener(const char*, dispatch_queue_t, uint64_t)
    __asm__("_xpc_connection_create_mach_service");

enum {
  kMaxLoggedMessages = 512,
  kMaxRootDumpBytes = 4096,
};

static const char kLogPath[] = "/private/var/logs/idroid-callservices.log";

static FILE* g_log;
static unsigned g_logged_messages;
static xpc_connection_t g_listeners[16];
static size_t g_listener_count;

// All listeners and peers target the main queue, so logging runs on one queue.
static void audit_log(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
static void audit_log(const char* fmt, ...) {
  char ts[32] = "0000-00-00T00:00:00Z";
  time_t now = time(NULL);
  struct tm utc;
  if (gmtime_r(&now, &utc)) strftime(ts, sizeof(ts), "%Y-%m-%dT%H:%M:%SZ", &utc);

  FILE* out = g_log ? g_log : stderr;
  fprintf(out, "%s idroid-callservices: ", ts);
  va_list ap;
  va_start(ap, fmt);
  vfprintf(out, fmt, ap);
  va_end(ap);
  fputc('\n', out);
  fflush(out);
}

// Service names present in iOS 27.2.1 (24B156) com.apple.telephonyutilities.callservicesd.plist.
static NSArray<NSString*>* service_names(void) {
  return @[
    @"com.apple.telephonyutilities.callservicesdaemon.callcapabilities",
    @"com.apple.telephonyutilities.callservicesdaemon.callprovidermanager",
    @"com.apple.telephonyutilities.callservicesdaemon.callstatecontroller",
    @"com.apple.telephonyutilities.callservicesdaemon.callhistorycontroller",
    @"com.apple.telephonyutilities.callservicesdaemon.callhistorymanager",
    @"com.apple.telephonyutilities.callservicesdaemon.conversationmanager",
    @"com.apple.telephonyutilities.callservicesdaemon.conversationprovidermanager",
    @"com.apple.telephonyutilities.callservicesdaemon.voip",
    @"com.apple.conversation.dialing",
    @"com.apple.callkit.callcontrollerhost",
    @"com.apple.callkit.callsourcehost",
    @"com.apple.callkit.service",
  ];
}

static const char* xpc_type_name(xpc_type_t type) {
  if (type == XPC_TYPE_DICTIONARY) return "dictionary";
  if (type == XPC_TYPE_ERROR) return "error";
  if (type == XPC_TYPE_CONNECTION) return "connection";
  return "other";
}

// xpc_copy_description truncates NSXPC "root" bplist17 data; dump the full payload as hex
// (bounded by kMaxRootDumpBytes) so selector names and arguments can be decoded offline.
static void dump_root_bytes(const char* service, xpc_connection_t peer, xpc_object_t message,
                            int has_reply) {
  size_t root_len = 0;
  const unsigned char* root = xpc_dictionary_get_data(message, "root", &root_len);
  if (!root || root_len == 0) return;
  uint64_t f_val = xpc_dictionary_get_uint64(message, "f");
  uint64_t proxynum = xpc_dictionary_get_uint64(message, "proxynum");
  uint64_t seq = xpc_dictionary_get_uint64(message, "sequence");
  const char* replysig = xpc_dictionary_get_string(message, "replysig") ?: "";
  size_t n = root_len < kMaxRootDumpBytes ? root_len : kMaxRootDumpBytes;
  static char hex[kMaxRootDumpBytes * 2 + 1];
  static const char kDigits[] = "0123456789abcdef";
  for (size_t i = 0; i < n; ++i) {
    hex[i * 2] = kDigits[root[i] >> 4];
    hex[i * 2 + 1] = kDigits[root[i] & 0x0f];
  }
  hex[n * 2] = '\0';
  audit_log("%s peer=%p has_reply=%d f=%llu proxynum=%llu seq=%llu replysig=%s root_len=%zu root_hex=%s%s",
            service, (__bridge void*)peer, has_reply,
            (unsigned long long)f_val, (unsigned long long)proxynum, (unsigned long long)seq,
            replysig, root_len, hex, n < root_len ? "..." : "");
}

static void log_message(const char* service, xpc_connection_t peer, xpc_object_t message,
                        int has_reply) {
  if (g_logged_messages >= kMaxLoggedMessages) return;
  ++g_logged_messages;
  xpc_type_t type = xpc_get_type(message);
  const char* kind = xpc_type_name(type);
  char* text = xpc_copy_description(message);
  if (text) {
    audit_log("%s peer=%p type=%s has_reply=%d request=%.4096s",
              service, (__bridge void*)peer, kind, has_reply, text);
    free(text);
  } else {
    audit_log("%s peer=%p type=%s has_reply=%d request=<unavailable>",
              service, (__bridge void*)peer, kind, has_reply);
  }
  if (type == XPC_TYPE_DICTIONARY) dump_root_bytes(service, peer, message, has_reply);
  if (g_logged_messages == kMaxLoggedMessages)
    audit_log("message log cap reached (%u)", (unsigned)kMaxLoggedMessages);
}

static void handle_message(const char* service, xpc_connection_t peer, xpc_object_t message) {
  if (xpc_get_type(message) == XPC_TYPE_ERROR) {
    audit_log("%s peer=%p error=%s", service, (__bridge void*)peer,
              xpc_dictionary_get_string(message, XPC_ERROR_KEY_DESCRIPTION) ?: "unknown");
    xpc_connection_cancel(peer);
    return;
  }
  if (xpc_get_type(message) != XPC_TYPE_DICTIONARY) {
    log_message(service, peer, message, 0);
    return;
  }

  // Keep this reply machine-readable for the next protocol-audit pass.  CallKit must receive
  // a real, version-specific acknowledgement before this is changed to fulfilled=true.
  xpc_object_t reply = xpc_dictionary_create_reply(message);
  log_message(service, peer, message, reply != NULL);
  if (!reply) return; // one-way notification
  xpc_dictionary_set_string(reply, "idroid.result", "unsupported-private-protocol");
  xpc_dictionary_set_uint64(reply, "idroid.protocol", 1);
  xpc_dictionary_set_bool(reply, "fulfilled", false);
  xpc_connection_send_message(peer, reply);
}

static void start_service(NSString* name) {
  const char* service = name.UTF8String;
  xpc_connection_t listener = mach_listener(
      service, dispatch_get_main_queue(), XPC_CONNECTION_MACH_SERVICE_LISTENER);
  if (!listener) {
    audit_log("cannot create listener for %s", service);
    return;
  }
  xpc_connection_set_event_handler(listener, ^(xpc_object_t event) {
    if (xpc_get_type(event) == XPC_TYPE_CONNECTION) {
      xpc_connection_t peer = event;
      audit_log("%s accepted peer=%p", service, (__bridge void*)peer);
      xpc_connection_set_target_queue(peer, dispatch_get_main_queue());
      xpc_connection_set_event_handler(peer, ^(xpc_object_t message) {
        handle_message(service, peer, message);
      });
      xpc_connection_resume(peer);
    } else if (xpc_get_type(event) == XPC_TYPE_ERROR) {
      audit_log("%s listener error=%s", service,
                xpc_dictionary_get_string(event, XPC_ERROR_KEY_DESCRIPTION) ?: "unknown");
    }
  });
  xpc_connection_resume(listener);
  if (g_listener_count < sizeof(g_listeners) / sizeof(g_listeners[0]))
    g_listeners[g_listener_count++] = listener;
  audit_log("registered %s", service);
}

int main(void) {
  @autoreleasepool {
    g_log = fopen(kLogPath, "a");
    audit_log("starting pid=%d log=%s", (int)getpid(), g_log ? kLogPath : "<stderr>");
    for (NSString* name in service_names()) start_service(name);
    dispatch_main();
  }
  return 0;
}
