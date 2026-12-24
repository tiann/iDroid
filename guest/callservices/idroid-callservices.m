// SPDX-License-Identifier: GPL-3.0-or-later

// Diagnostic CallKit endpoint for iDroid.  The real callservicesd protocol is private and
// changes between iOS releases.  This process deliberately records the XPC request shape and
// returns an explicit unsupported reply until a captured 27.2.1 request has been decoded.
// It must never claim that a carrier action succeeded before Android Telecom confirms it.
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>
#include <xpc/xpc.h>

// xpc_connection_create_mach_service is unavailable in the public iOS SDK header;
// bind directly to the exported libxpc symbol, matching guest/dns/idroid-dns.c.
extern XPC_RETURNS_RETAINED xpc_connection_t mach_listener(const char*, dispatch_queue_t, uint64_t)
    __asm__("_xpc_connection_create_mach_service");

static xpc_connection_t g_listeners[8];
static size_t g_listener_count;

static NSArray<NSString*>* service_names(void) {
  return @[
    @"com.apple.telephonyutilities.callservicesdaemon.callprovidermanager",
    @"com.apple.telephonyutilities.callservicesdaemon.callcontroller",
    @"com.apple.telephonyutilities.callservicesdaemon.callstatecontroller",
    @"com.apple.telephonyutilities.callservicesdaemon.voip",
    @"com.apple.callkit.callcontrollerhost",
    @"com.apple.callkit.callsourcehost",
    @"com.apple.callkit.service",
  ];
}

static void log_message(const char* service, xpc_object_t message) {
  char* text = xpc_copy_description(message);
  if (text) {
    NSLog(@"idroid-callservices: %s request %s", service, text);
    free(text);
  } else {
    NSLog(@"idroid-callservices: %s request <unavailable>", service);
  }
}

static void handle_message(const char* service, xpc_connection_t peer, xpc_object_t message) {
  if (xpc_get_type(message) == XPC_TYPE_ERROR) {
    NSLog(@"idroid-callservices: %s peer error %s", service,
          xpc_dictionary_get_string(message, XPC_ERROR_KEY_DESCRIPTION) ?: "unknown");
    return;
  }
  log_message(service, message);
  if (xpc_get_type(message) != XPC_TYPE_DICTIONARY) return;

  // Keep this reply machine-readable for the next protocol-audit pass.  CallKit must receive
  // a real, version-specific acknowledgement before this is changed to fulfilled=true.
  xpc_object_t reply = xpc_dictionary_create_reply(message);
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
    NSLog(@"idroid-callservices: cannot create listener for %s", service);
    return;
  }
  xpc_connection_set_event_handler(listener, ^(xpc_object_t event) {
    if (xpc_get_type(event) == XPC_TYPE_CONNECTION) {
      xpc_connection_t peer = event;
      xpc_connection_set_target_queue(peer, dispatch_get_main_queue());
      xpc_connection_set_event_handler(peer, ^(xpc_object_t message) {
        handle_message(service, peer, message);
      });
      xpc_connection_resume(peer);
    } else if (xpc_get_type(event) == XPC_TYPE_ERROR) {
      NSLog(@"idroid-callservices: %s listener error %s", service,
            xpc_dictionary_get_string(event, XPC_ERROR_KEY_DESCRIPTION) ?: "unknown");
    }
  });
  xpc_connection_resume(listener);
  if (g_listener_count < sizeof(g_listeners) / sizeof(g_listeners[0]))
    g_listeners[g_listener_count++] = listener;
  NSLog(@"idroid-callservices: registered %s", service);
}

int main(void) {
  @autoreleasepool {
    for (NSString* name in service_names()) start_service(name);
    dispatch_main();
  }
  return 0;
}
