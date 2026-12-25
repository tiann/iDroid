// SPDX-License-Identifier: GPL-3.0-or-later

// CallKit / callservicesd NSXPC server prototype for iDroid (iOS 27.2.1, 24B156).
// Hosts real NSXPCListener endpoints for callstatecontroller and callprovidermanager using the
// selectors captured live on OnePlus Nord CE5, logs every incoming invocation (including any
// previously unseen TUCallServicesXPCServer selector such as the outgoing dial request) to
// /private/var/logs/idroid-callservices.log, and still keeps the remaining diagnostic services
// passive without forging carrier call success.
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>
#include <dlfcn.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <xpc/xpc.h>

// xpc_connection_create_mach_service is unavailable in the public iOS SDK header;
// bind directly to the exported libxpc symbol, matching guest/dns/idroid-dns.c.
extern XPC_RETURNS_RETAINED xpc_connection_t mach_listener(const char*, dispatch_queue_t, uint64_t)
    __asm__("_xpc_connection_create_mach_service");

enum {
  kMaxLoggedMessages = 1024,
};

static const char kLogPath[] = "/private/var/logs/idroid-callservices.log";
static const char kTelephonyUtilitiesPath[] =
    "/System/Library/PrivateFrameworks/TelephonyUtilities.framework/TelephonyUtilities";

static pthread_mutex_t g_log_lock = PTHREAD_MUTEX_INITIALIZER;
static FILE* g_log;
static unsigned g_logged_messages;

static NSMutableArray* g_retained;
static xpc_connection_t g_xpc_listeners[16];
static size_t g_xpc_listener_count;
static id g_anon_endpoint;

static Class g_xpc_listener_cls;
static Class g_xpc_interface_cls;

static void audit_log(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
static void audit_log(const char* fmt, ...) {
  char ts[32] = "0000-00-00T00:00:00Z";
  time_t now = time(NULL);
  struct tm utc;
  if (gmtime_r(&now, &utc)) strftime(ts, sizeof(ts), "%Y-%m-%dT%H:%M:%SZ", &utc);

  pthread_mutex_lock(&g_log_lock);
  FILE* out = g_log ? g_log : stderr;
  fprintf(out, "%s idroid-callservices: ", ts);
  va_list ap;
  va_start(ap, fmt);
  vfprintf(out, fmt, ap);
  va_end(ap);
  fputc('\n', out);
  fflush(out);
  pthread_mutex_unlock(&g_log_lock);
}

static BOOL take_log_slot(void) {
  pthread_mutex_lock(&g_log_lock);
  BOOL ok = g_logged_messages < kMaxLoggedMessages;
  if (ok) ++g_logged_messages;
  BOOL hit_cap = ok && (g_logged_messages == kMaxLoggedMessages);
  pthread_mutex_unlock(&g_log_lock);
  if (hit_cap) audit_log("message log cap reached (%u)", (unsigned)kMaxLoggedMessages);
  return ok;
}

static void retain_obj(id obj) {
  if (!obj) return;
  if (!g_retained) g_retained = [NSMutableArray new];
  [g_retained addObject:obj];
}

// Allocate and call a single-object initializer (e.g. initWithMachServiceName:) without
// triggering iOS SDK API_UNAVAILABLE errors, keeping ARC ownership exact on arm64e.
static id alloc_init_with_obj(Class cls, const char* init_name, id arg) {
  if (!cls) return nil;
  SEL sel = sel_registerName(init_name);
  id allocated = [cls alloc];
  if (!allocated) return nil;
  if (![allocated respondsToSelector:sel]) return nil;
  void* (*init_fn)(void*, SEL, void*) = (void* (*)(void*, SEL, void*))objc_msgSend;
  return (__bridge_transfer id)init_fn((__bridge_retained void*)allocated, sel, (__bridge void*)arg);
}

static id call_id_0(id target, const char* sel_name) {
  if (!target) return nil;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return nil;
  id (*fn)(id, SEL) = (id (*)(id, SEL))objc_msgSend;
  return fn(target, sel);
}

static id call_id_1(id target, const char* sel_name, id arg) {
  if (!target) return nil;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return nil;
  id (*fn)(id, SEL, id) = (id (*)(id, SEL, id))objc_msgSend;
  return fn(target, sel, arg);
}

static void call_void_0(id target, const char* sel_name) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL) = (void (*)(id, SEL))objc_msgSend;
  fn(target, sel);
}

static void call_void_1(id target, const char* sel_name, id arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, id) = (void (*)(id, SEL, id))objc_msgSend;
  fn(target, sel, arg);
}

static void call_void_bool(id target, const char* sel_name, BOOL arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, BOOL) = (void (*)(id, SEL, BOOL))objc_msgSend;
  fn(target, sel, arg);
}

static void dump_protocol_methods(const char* name) {
  Protocol* proto = NSProtocolFromString([NSString stringWithUTF8String:name]);
  if (!proto) {
    audit_log("introspect protocol %s: <missing>", name);
    return;
  }
  unsigned int req_count = 0, opt_count = 0;
  struct objc_method_description* req =
      protocol_copyMethodDescriptionList(proto, YES, YES, &req_count);
  struct objc_method_description* opt =
      protocol_copyMethodDescriptionList(proto, NO, YES, &opt_count);
  audit_log("introspect protocol %s: required=%u optional=%u", name, req_count, opt_count);
  for (unsigned int i = 0; i < req_count; ++i)
    audit_log("  [req] %s | %s", sel_getName(req[i].name), req[i].types ?: "");
  for (unsigned int i = 0; i < opt_count; ++i)
    audit_log("  [opt] %s | %s", sel_getName(opt[i].name), opt[i].types ?: "");
  free(req);
  free(opt);
}

static void dump_matching_class_methods(const char* cls_name, const char* needle) {
  Class cls = NSClassFromString([NSString stringWithUTF8String:cls_name]);
  if (!cls) {
    audit_log("introspect class %s: <missing>", cls_name);
    return;
  }
  unsigned int count = 0;
  Method* methods = class_copyMethodList(object_getClass(cls), &count);
  audit_log("introspect class +%s (%u methods matching '%s')", cls_name, count, needle);
  for (unsigned int i = 0; i < count; ++i) {
    const char* name = sel_getName(method_getName(methods[i]));
    if (!needle[0] || strcasestr(name, needle))
      audit_log("  +%s | %s", name, method_getTypeEncoding(methods[i]) ?: "");
  }
  free(methods);
}

static void dump_matching_instance_methods(const char* cls_name, const char* needle) {
  Class cls = NSClassFromString([NSString stringWithUTF8String:cls_name]);
  if (!cls) {
    audit_log("introspect class %s: <missing>", cls_name);
    return;
  }
  unsigned int count = 0;
  Method* methods = class_copyMethodList(cls, &count);
  audit_log("introspect instance -%s (%u methods matching '%s')", cls_name, count, needle);
  for (unsigned int i = 0; i < count; ++i) {
    const char* name = sel_getName(method_getName(methods[i]));
    if (!needle[0] || strcasestr(name, needle))
      audit_log("  -%s | %s", name, method_getTypeEncoding(methods[i]) ?: "");
  }
  free(methods);
}

static void dump_class_protocols(const char* cls_name) {
  Class cls = NSClassFromString([NSString stringWithUTF8String:cls_name]);
  if (!cls) return;
  unsigned int count = 0;
  Protocol* __unsafe_unretained* protos = class_copyProtocolList(cls, &count);
  audit_log("introspect protocols of %s: %u", cls_name, count);
  for (unsigned int i = 0; i < count; ++i)
    audit_log("  <protocol> %s", protocol_getName(protos[i]));
  free(protos);
}

static void introspect_telephony_utilities(void) {
  void* handle = dlopen(kTelephonyUtilitiesPath, RTLD_NOW);
  audit_log("dlopen TelephonyUtilities: %s%s", handle ? "ok" : "failed: ",
            handle ? "" : (dlerror() ?: "unknown"));
  const char* classes[] = {
    "TUCallProvider",
    "TUCallServicesClientCapabilities",
    "TUCallCapabilities",
    "TUCallCapabilitiesState",
    "TUCallCapabilitiesXPCClient",
    "TUHandle",
    "TUDialRequest",
    "TUCallServicesInterface",
    "TUCallProviderManager",
    "TUCallProviderManagerXPCClient",
    "TUCallServicesXPCClient",
  };
  for (size_t i = 0; i < sizeof(classes) / sizeof(classes[0]); ++i) {
    Class c = NSClassFromString([NSString stringWithUTF8String:classes[i]]);
    audit_log("class %s: %s", classes[i], c ? "present" : "missing");
  }
  dump_class_protocols("TUCallServicesInterface");
  dump_matching_class_methods("TUCallServicesInterface", "interface");
  dump_matching_class_methods("TUCallCapabilities", "interface");
  dump_matching_class_methods("TUCallCapabilitiesXPCClient", "interface");
  dump_matching_class_methods("TUCallProviderManager", "interface");
  dump_matching_class_methods("TUCallProviderManagerXPCClient", "interface");
  dump_matching_instance_methods("TUCallCapabilitiesState", "set");
  dump_protocol_methods("TUCallCapabilitiesXPCServer");
  dump_protocol_methods("TUCallServicesXPCServer");
  dump_protocol_methods("TUCallProviderManagerXPCServer");
  dump_protocol_methods("TUCallServicesProxyCallActions");
}

static BOOL protocol_has_selector(Protocol* proto, SEL sel) {
  if (!proto || !sel) return NO;
  if (protocol_getMethodDescription(proto, sel, YES, YES).name != NULL) return YES;
  if (protocol_getMethodDescription(proto, sel, NO, YES).name != NULL) return YES;
  return NO;
}

static NSMethodSignature* protocol_signature_for_selector(Protocol* proto, SEL sel) {
  if (!proto || !sel) return nil;
  struct objc_method_description desc = protocol_getMethodDescription(proto, sel, YES, YES);
  if (!desc.name) desc = protocol_getMethodDescription(proto, sel, NO, YES);
  if (!desc.types) return nil;
  return [NSMethodSignature signatureWithObjCTypes:desc.types];
}

static void log_invocation(const char* tag, NSInvocation* inv) {
  if (!take_log_slot()) return;
  NSMethodSignature* sig = inv.methodSignature;
  NSMutableString* details = [NSMutableString string];
  for (NSUInteger i = 2; i < sig.numberOfArguments; ++i) {
    const char* t = [sig getArgumentTypeAtIndex:i];
    if (i > 2) [details appendString:@", "];
    if (!t) {
      [details appendString:@"<nulltype>"];
      continue;
    }
    if (t[0] == '@' && t[1] == '?') {
      [details appendString:@"<block>"];
    } else if (t[0] == '@') {
      __unsafe_unretained id obj = nil;
      [inv getArgument:&obj atIndex:i];
      @try {
        [details appendFormat:@"%@(%@)", obj ? NSStringFromClass([obj class]) : @"nil",
                              obj ? [obj description] : @"nil"];
      } @catch (NSException* ex) {
        [details appendFormat:@"<desc exception: %@>", ex.name];
      }
    } else if (t[0] == 'B') {
      BOOL b = NO;
      [inv getArgument:&b atIndex:i];
      [details appendFormat:@"BOOL(%d)", b ? 1 : 0];
    } else if (t[0] == 'q' || t[0] == 'i' || t[0] == 'l') {
      long long v = 0;
      [inv getArgument:&v atIndex:i];
      [details appendFormat:@"%s(%lld)", t, v];
    } else {
      [details appendFormat:@"<%s>", t];
    }
  }
  audit_log("%s UNHANDLED sel=%s args=[%.3072s]", tag, sel_getName(inv.selector),
            details.UTF8String);
}

static id find_server_interface(Protocol* proto, const char* const* candidates, size_t n) {
  for (size_t i = 0; i < n; i += 2) {
    Class cls = NSClassFromString([NSString stringWithUTF8String:candidates[i]]);
    SEL sel = sel_registerName(candidates[i + 1]);
    if (!cls || ![cls respondsToSelector:sel]) continue;
    id (*fn)(Class, SEL) = (id (*)(Class, SEL))objc_msgSend;
    @try {
      id iface = fn(cls, sel);
      if (iface && g_xpc_interface_cls && [iface isKindOfClass:g_xpc_interface_cls]) {
        audit_log("using server interface +[%s %s]", candidates[i], candidates[i + 1]);
        return iface;
      }
    } @catch (NSException* ex) {
      audit_log("server interface +[%s %s] threw %s: %s", candidates[i], candidates[i + 1],
                ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    }
  }
  if (proto && g_xpc_interface_cls) {
    id iface = call_id_1(g_xpc_interface_cls, "interfaceWithProtocol:", (id)proto);
    if (iface) {
      audit_log("using fallback interfaceWithProtocol:%s", protocol_getName(proto));
      return iface;
    }
  }
  return nil;
}

static NSString* safe_desc(id obj) {
  if (!obj) return @"nil";
  @try {
    return [obj description] ?: @"<nil desc>";
  } @catch (NSException* ex) {
    return [NSString stringWithFormat:@"<desc exception: %@>", ex.name];
  }
}

// Fallback protocols containing the exact selectors captured live on iOS 27.2.1 (24B156).
@protocol IDroidCallStateFallback
- (void)setClientCapabilities:(id)capabilities;
- (void)fetchAnonymousXPCEndpoint:(void (^)(id endpoint, NSError* error))reply;
- (void)registerAnonymousXPCEndpoint:(id)endpoint;
- (void)localRoutesByUniqueIdentifier:(void (^)(NSDictionary* routes))reply;
- (void)requestInitialState:(void (^)(NSArray* calls))reply;
- (void)containsRestrictedHandle:(id)handle
             forBundleIdentifier:(NSString*)bundleIdentifier
            performSynchronously:(BOOL)performSynchronously
                           reply:(void (^)(BOOL restricted))reply;
- (void)shouldSuppressInCallStatusBar:(BOOL)suppress;
@end

@protocol IDroidCallProviderFallback
- (void)providersByIdentifier:
    (void (^)(NSDictionary* local, NSDictionary* paired, NSDictionary* defaults))reply;
@end

@interface IDroidCallStateServer : NSObject <IDroidCallStateFallback>
@property(nonatomic, assign) Protocol* serverProtocol;
@end

@implementation IDroidCallStateServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return protocol_signature_for_selector(self.serverProtocol, aSelector);
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_invocation("callstatecontroller", anInvocation);
}

- (void)setClientCapabilities:(id)capabilities {
  if (take_log_slot())
    audit_log("callstatecontroller setClientCapabilities: %.2048s",
              safe_desc(capabilities).UTF8String);
}

- (void)fetchAnonymousXPCEndpoint:(void (^)(id endpoint, NSError* error))reply {
  if (take_log_slot())
    audit_log("callstatecontroller fetchAnonymousXPCEndpoint: returning %p",
              (__bridge void*)g_anon_endpoint);
  if (reply) reply(g_anon_endpoint, nil);
}

- (void)registerAnonymousXPCEndpoint:(id)endpoint {
  if (take_log_slot())
    audit_log("callstatecontroller registerAnonymousXPCEndpoint: %s",
              safe_desc(endpoint).UTF8String);
}

- (void)localRoutesByUniqueIdentifier:(void (^)(NSDictionary* routes))reply {
  if (take_log_slot())
    audit_log("callstatecontroller localRoutesByUniqueIdentifier: returning @{}");
  if (reply) reply(@{});
}

- (void)requestInitialState:(void (^)(NSArray* calls))reply {
  if (take_log_slot()) audit_log("callstatecontroller requestInitialState: returning @[]");
  if (reply) reply(@[]);
}

- (void)containsRestrictedHandle:(id)handle
             forBundleIdentifier:(NSString*)bundleIdentifier
            performSynchronously:(BOOL)performSynchronously
                           reply:(void (^)(BOOL restricted))reply {
  if (take_log_slot())
    audit_log("callstatecontroller containsRestrictedHandle: handle=%.1024s bundle=%s sync=%d -> NO",
              safe_desc(handle).UTF8String,
              bundleIdentifier ? bundleIdentifier.UTF8String : "<nil>",
              performSynchronously ? 1 : 0);
  if (reply) reply(NO);
}

- (void)shouldSuppressInCallStatusBar:(BOOL)suppress {
  if (take_log_slot())
    audit_log("callstatecontroller shouldSuppressInCallStatusBar: %d", suppress ? 1 : 0);
}

@end

static id build_telephony_provider(void) {
  Class cls = NSClassFromString(@"TUCallProvider");
  if (!cls) {
    audit_log("build_telephony_provider: TUCallProvider class missing");
    return nil;
  }
  @try {
    id provider = alloc_init_with_obj(cls, "initWithIdentifier:", @"com.apple.coretelephony");
    if (!provider) {
      audit_log("build_telephony_provider: initWithIdentifier: returned nil");
      return nil;
    }
    call_void_1(provider, "setLocalizedName:", @"Phone");
    call_void_1(provider, "setBundleIdentifier:", @"com.apple.mobilephone");
    call_void_bool(provider, "setSupportsAudioOnly:", YES);
    call_void_bool(provider, "setSupportsRecents:", YES);
    call_void_bool(provider, "setSupportsEmergency:", NO);
    call_void_bool(provider, "setSupportsVoicemail:", NO);
    // TUHandleTypePhoneNumber == 2
    call_void_1(provider, "setSupportedHandleTypes:", [NSSet setWithObject:@2]);
    NSError* err = nil;
    NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:provider
                                             requiringSecureCoding:YES
                                                             error:&err];
    if (!archived) {
      audit_log("build_telephony_provider: NSSecureCoding failed: %s",
                safe_desc(err).UTF8String);
      return nil;
    }
    audit_log("build_telephony_provider: ready (%lu bytes): %.512s",
              (unsigned long)archived.length, safe_desc(provider).UTF8String);
    return provider;
  } @catch (NSException* ex) {
    audit_log("build_telephony_provider: threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return nil;
  }
}

@protocol IDroidCallCapabilitiesFallback
- (void)callCapabilitiesState:(void (^)(id state))reply;
@end

static id build_call_capabilities_state(void) {
  Class cls = NSClassFromString(@"TUCallCapabilitiesState");
  if (!cls) {
    audit_log("build_call_capabilities_state: TUCallCapabilitiesState class missing");
    return nil;
  }
  @try {
    id state = [cls new];
    if (!state) {
      audit_log("build_call_capabilities_state: new returned nil");
      return nil;
    }
    call_void_bool(state, "setSupportsTelephonyCalls:", YES);
    call_void_bool(state, "setSupportsDisplayingTelephonyCalls:", YES);
    call_void_bool(state, "setSupportsPrimaryCalling:", YES);
    call_void_bool(state, "setSupportsBasebandCalling:", YES);
    call_void_bool(state, "setSupportsCellularData:", YES);
    call_void_bool(state, "setCanAttemptTelephonyCallsWithoutCellularConnection:", YES);
    call_void_bool(state, "setSupportsRelayCalling:", NO);
    call_void_bool(state, "setRelayCallingEnabled:", NO);
    call_void_bool(state, "setSupportsFaceTimeAudioCalls:", NO);
    call_void_bool(state, "setSupportsFaceTimeVideoCalls:", NO);
    call_void_bool(state, "setSupportsDisplayingFaceTimeAudioCalls:", NO);
    call_void_bool(state, "setSupportsDisplayingFaceTimeVideoCalls:", NO);
    call_void_bool(state, "setAccountsMatchForSecondaryCalling:", NO);
    call_void_bool(state, "setAccountsSupportSecondaryCalling:", NO);
    call_void_bool(state, "setSupportsEmergencyCalling:", NO);
    NSError* err = nil;
    NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:state
                                             requiringSecureCoding:YES
                                                             error:&err];
    if (!archived) {
      audit_log("build_call_capabilities_state: NSSecureCoding failed: %s",
                safe_desc(err).UTF8String);
      return nil;
    }
    audit_log("build_call_capabilities_state: ready (%lu bytes): %.1024s",
              (unsigned long)archived.length, safe_desc(state).UTF8String);
    return state;
  } @catch (NSException* ex) {
    audit_log("build_call_capabilities_state: threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return nil;
  }
}

@interface IDroidCallCapabilitiesServer : NSObject <IDroidCallCapabilitiesFallback>
@property(nonatomic, assign) Protocol* serverProtocol;
@property(nonatomic, strong) id capabilitiesState;
@end

@implementation IDroidCallCapabilitiesServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return protocol_signature_for_selector(self.serverProtocol, aSelector);
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_invocation("callcapabilities", anInvocation);
}

- (void)callCapabilitiesState:(void (^)(id state))reply {
  if (take_log_slot())
    audit_log("callcapabilities callCapabilitiesState: returning %s",
              self.capabilitiesState ? "TUCallCapabilitiesState" : "nil");
  if (reply) reply(self.capabilitiesState);
}

@end

@interface IDroidCallProviderServer : NSObject <IDroidCallProviderFallback>
@property(nonatomic, assign) Protocol* serverProtocol;
@property(nonatomic, strong) id telephonyProvider;
@end

@implementation IDroidCallProviderServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return protocol_signature_for_selector(self.serverProtocol, aSelector);
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_invocation("callprovidermanager", anInvocation);
}

- (void)providersByIdentifier:
    (void (^)(NSDictionary* local, NSDictionary* paired, NSDictionary* defaults))reply {
  NSDictionary* local =
      self.telephonyProvider ? @{@"com.apple.coretelephony": self.telephonyProvider} : @{};
  if (take_log_slot())
    audit_log("callprovidermanager providersByIdentifier: local=%lu paired=0 default=0",
              (unsigned long)local.count);
  if (reply) reply(local, @{}, @{});
}

@end

@interface IDroidListenerDelegate : NSObject
@property(nonatomic, copy) NSString* serviceName;
@property(nonatomic, strong) id exportedInterface;
@property(nonatomic, strong) id exportedObject;
@end

@implementation IDroidListenerDelegate

- (BOOL)listener:(id)listener shouldAcceptNewConnection:(id)conn {
  (void)listener;
  audit_log("nsxpc %s accepted conn=%p", self.serviceName.UTF8String, (__bridge void*)conn);
  if (!self.exportedInterface || !self.exportedObject) {
    audit_log("nsxpc %s missing exported interface/object", self.serviceName.UTF8String);
    return NO;
  }
  @try {
    call_void_1(conn, "setExportedInterface:", self.exportedInterface);
    call_void_1(conn, "setExportedObject:", self.exportedObject);
    NSString* svc = self.serviceName;
    void* conn_ptr = (__bridge void*)conn;
    call_void_1(conn, "setInterruptionHandler:", ^{
      audit_log("nsxpc %s conn=%p interrupted", svc.UTF8String, conn_ptr);
    });
    call_void_1(conn, "setInvalidationHandler:", ^{
      audit_log("nsxpc %s conn=%p invalidated", svc.UTF8String, conn_ptr);
    });
    call_void_0(conn, "resume");
    return YES;
  } @catch (NSException* ex) {
    audit_log("nsxpc %s accept threw %s: %s", self.serviceName.UTF8String,
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return NO;
  }
}

@end

static void start_nsxpc_service(NSString* name, id exported_interface, id exported_object) {
  id listener = alloc_init_with_obj(g_xpc_listener_cls, "initWithMachServiceName:", name);
  if (!listener) {
    audit_log("nsxpc cannot create listener for %s", name.UTF8String);
    return;
  }
  IDroidListenerDelegate* delegate = [IDroidListenerDelegate new];
  delegate.serviceName = name;
  delegate.exportedInterface = exported_interface;
  delegate.exportedObject = exported_object;
  call_void_1(listener, "setDelegate:", delegate);
  call_void_0(listener, "resume");
  retain_obj(delegate);
  retain_obj(listener);
  audit_log("nsxpc registered %s", name.UTF8String);
}

static void start_passive_xpc_service(NSString* name) {
  const char* service = name.UTF8String;
  xpc_connection_t listener = mach_listener(
      service, dispatch_get_main_queue(), XPC_CONNECTION_MACH_SERVICE_LISTENER);
  if (!listener) {
    audit_log("xpc cannot create listener for %s", service);
    return;
  }
  xpc_connection_set_event_handler(listener, ^(xpc_object_t event) {
    if (xpc_get_type(event) == XPC_TYPE_CONNECTION) {
      xpc_connection_t peer = event;
      audit_log("xpc %s accepted peer=%p", service, (__bridge void*)peer);
      xpc_connection_set_target_queue(peer, dispatch_get_main_queue());
      xpc_connection_set_event_handler(peer, ^(xpc_object_t message) {
        if (xpc_get_type(message) == XPC_TYPE_ERROR) {
          audit_log("xpc %s peer=%p error=%s", service, (__bridge void*)peer,
                    xpc_dictionary_get_string(message, XPC_ERROR_KEY_DESCRIPTION) ?: "unknown");
          xpc_connection_cancel(peer);
          return;
        }
        if (take_log_slot()) {
          char* desc = xpc_copy_description(message);
          audit_log("xpc %s peer=%p msg=%.2048s", service, (__bridge void*)peer,
                    desc ?: "<unavailable>");
          free(desc);
        }
      });
      xpc_connection_resume(peer);
    } else if (xpc_get_type(event) == XPC_TYPE_ERROR) {
      audit_log("xpc %s listener error=%s", service,
                xpc_dictionary_get_string(event, XPC_ERROR_KEY_DESCRIPTION) ?: "unknown");
    }
  });
  xpc_connection_resume(listener);
  if (g_xpc_listener_count < sizeof(g_xpc_listeners) / sizeof(g_xpc_listeners[0]))
    g_xpc_listeners[g_xpc_listener_count++] = listener;
  audit_log("xpc passive registered %s", service);
}

static NSArray<NSString*>* passive_service_names(void) {
  return @[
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

int main(void) {
  @autoreleasepool {
    g_log = fopen(kLogPath, "a");
    audit_log("starting pid=%d log=%s", (int)getpid(), g_log ? kLogPath : "<stderr>");

    g_xpc_listener_cls = NSClassFromString(@"NSXPCListener");
    g_xpc_interface_cls = NSClassFromString(@"NSXPCInterface");
    audit_log("NSXPCListener=%s NSXPCInterface=%s",
              g_xpc_listener_cls ? "present" : "missing",
              g_xpc_interface_cls ? "present" : "missing");

    introspect_telephony_utilities();

    // Anonymous NSXPC listener returned from fetchAnonymousXPCEndpoint:.
    id anon_listener = call_id_0(g_xpc_listener_cls, "anonymousListener");
    IDroidCallStateServer* state_server = [IDroidCallStateServer new];
    Protocol* state_proto = NSProtocolFromString(@"TUCallServicesXPCServer");
    state_server.serverProtocol = state_proto ?: @protocol(IDroidCallStateFallback);

    static const char* const kStateIfaceCandidates[] = {
      "TUCallServicesXPCClient", "callServicesServerXPCInterface",
      "TUCallServicesInterface", "callServicesServerXPCInterface",
      "TUCallServicesXPCClient", "serverXPCInterface",
      "TUCallServicesInterface", "serverXPCInterface",
    };
    id state_iface = find_server_interface(
        state_server.serverProtocol, kStateIfaceCandidates,
        sizeof(kStateIfaceCandidates) / sizeof(kStateIfaceCandidates[0]));

    if (anon_listener && state_iface) {
      IDroidListenerDelegate* anon_del = [IDroidListenerDelegate new];
      anon_del.serviceName = @"anonymous-callstate";
      anon_del.exportedInterface = state_iface;
      anon_del.exportedObject = state_server;
      call_void_1(anon_listener, "setDelegate:", anon_del);
      call_void_0(anon_listener, "resume");
      g_anon_endpoint = call_id_0(anon_listener, "endpoint");
      retain_obj(anon_del);
      retain_obj(anon_listener);
      retain_obj(g_anon_endpoint);
      audit_log("anonymous listener ready endpoint=%p", (__bridge void*)g_anon_endpoint);
    }

    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.callstatecontroller",
                        state_iface, state_server);

    IDroidCallProviderServer* provider_server = [IDroidCallProviderServer new];
    Protocol* provider_proto = NSProtocolFromString(@"TUCallProviderManagerXPCServer");
    provider_server.serverProtocol = provider_proto ?: @protocol(IDroidCallProviderFallback);
    provider_server.telephonyProvider = build_telephony_provider();

    static const char* const kProviderIfaceCandidates[] = {
      "TUCallProviderManagerXPCClient", "callProviderManagerServerXPCInterface",
      "TUCallProviderManager", "callProviderManagerServerXPCInterface",
      "TUCallProviderManagerXPCClient", "serverXPCInterface",
      "TUCallProviderManager", "serverXPCInterface",
    };
    id provider_iface = find_server_interface(
        provider_server.serverProtocol, kProviderIfaceCandidates,
        sizeof(kProviderIfaceCandidates) / sizeof(kProviderIfaceCandidates[0]));

    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.callprovidermanager",
                        provider_iface, provider_server);

    IDroidCallCapabilitiesServer* caps_server = [IDroidCallCapabilitiesServer new];
    Protocol* caps_proto = NSProtocolFromString(@"TUCallCapabilitiesXPCServer");
    caps_server.serverProtocol = caps_proto ?: @protocol(IDroidCallCapabilitiesFallback);
    caps_server.capabilitiesState = build_call_capabilities_state();

    static const char* const kCapsIfaceCandidates[] = {
      "TUCallCapabilitiesXPCClient", "callCapabilitiesServerXPCInterface",
      "TUCallCapabilities", "callCapabilitiesServerXPCInterface",
      "TUCallCapabilitiesXPCClient", "serverXPCInterface",
      "TUCallCapabilities", "serverXPCInterface",
    };
    id caps_iface = find_server_interface(
        caps_server.serverProtocol, kCapsIfaceCandidates,
        sizeof(kCapsIfaceCandidates) / sizeof(kCapsIfaceCandidates[0]));

    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.callcapabilities",
                        caps_iface, caps_server);

    for (NSString* name in passive_service_names()) start_passive_xpc_service(name);
    dispatch_main();
  }
  return 0;
}
