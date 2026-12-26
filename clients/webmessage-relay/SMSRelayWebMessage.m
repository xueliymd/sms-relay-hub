#import <Foundation/Foundation.h>
#import <dlfcn.h>
#import <objc/runtime.h>
#import <os/log.h>
#import "SMSRelayWebMessageClient.h"
#import "SMSRelayVoiceSync.h"

// Resolve the installed Substrate-compatible hook API, including Chimera's
// Substitute implementation. No jailbreak hook library is bundled here.
typedef void (*SMSRelayHookMessage)(Class, SEL, IMP, IMP *);
static void (*SMSRelayOriginalReceived)(id, SEL, NSString *);

static void SMSRelayReceived(id receiver, SEL selector, NSString *guid) {
    if ([guid isKindOfClass:[NSString class]] && guid.length > 0) {
        [[SMSRelayWebMessageClient sharedClient] enqueueIncomingGUID:guid];
    }
    if (SMSRelayOriginalReceived != NULL) {
        SMSRelayOriginalReceived(receiver, selector, guid);
    }
}

__attribute__((constructor)) static void SMSRelayInstallHook(void) {
    @autoreleasepool {
        if (![NSProcessInfo.processInfo.processName isEqualToString:@"WebMessage"]) {
            return;
        }
        Class watcher = objc_getClass("IPCWatcher");
        SEL selector = sel_registerName("handleReceivedTextWithCallback:");
        if (!watcher || class_getInstanceMethod(watcher, selector) == NULL) {
            os_log_error(OS_LOG_DEFAULT, "SMSRelay: WebMessage callback unavailable");
            return;
        }
        SMSRelayHookMessage hook = (SMSRelayHookMessage)dlsym(RTLD_DEFAULT, "MSHookMessageEx");
        if (hook == NULL) {
            void *library = dlopen("/usr/lib/libsubstrate.dylib", RTLD_NOW | RTLD_GLOBAL);
            if (library != NULL) hook = (SMSRelayHookMessage)dlsym(library, "MSHookMessageEx");
        }
        if (hook == NULL) {
            os_log_error(OS_LOG_DEFAULT, "SMSRelay: Substrate hook API unavailable");
            return;
        }
        hook(watcher, selector, (IMP)SMSRelayReceived, (IMP *)&SMSRelayOriginalReceived);
        [[SMSRelayVoiceSync sharedSync] start];
        os_log_info(OS_LOG_DEFAULT, "SMSRelay: WebMessage relay hook installed");
    }
}
