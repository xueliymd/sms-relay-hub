#import <Foundation/Foundation.h>
#import <AVFoundation/AVFoundation.h>
#import <dlfcn.h>
#import <fcntl.h>
#import <objc/message.h>
#import <objc/runtime.h>
#import <os/log.h>
#import <sys/stat.h>
#import <unistd.h>

// Lightweight InCallService hook (iOS 12+ rootful) driven by the non-secret
// policy snapshot cached by SMSRelayWebMessage (WebMessage daemon).
// Never reads credentials or blocks the UI thread with network calls.

static NSString *const kVoicePolicyCachePath = @"/var/mobile/Library/Caches/com.smsrelay.voicepolicy.plist";
static NSString *const kVoiceAnswerLogPath = @"/var/mobile/Library/Caches/com.smsrelay.voiceanswer.log";
static NSString *const kVoiceRecordingsDir = @"/var/mobile/Documents/Recordings";
typedef void (*SMSRelayHookMessageFn)(Class, SEL, IMP, IMP *);
static void (*SMSRelayOrigCallViewDidLoad)(id, SEL);

static AVAudioRecorder *gSMSRelayActiveRecorder = nil;
static NSString *gSMSRelayActiveRecordPath = nil;
static dispatch_source_t gSMSRelayPollTimer = nil;
static NSUInteger gSMSRelaySessionSeq = 0;

static os_log_t SMSRelayAnswerLog(void) {
    static os_log_t log;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        log = os_log_create("com.smsrelay.webmessage", "voice-answer");
    });
    return log;
}

static void SMSRelayAppendDiag(NSString *event, NSString *detail) {
    @autoreleasepool {
        long long ts = (long long)[[NSDate date] timeIntervalSince1970];
        NSString *line = [NSString stringWithFormat:@"%lld %@ %@\n", ts, event ?: @"event", detail ?: @""];
        NSData *bytes = [line dataUsingEncoding:NSUTF8StringEncoding];
        if (bytes.length == 0) return;
        struct stat st;
        int flags = O_WRONLY | O_CREAT | O_APPEND | O_NOFOLLOW;
        if (stat(kVoiceAnswerLogPath.fileSystemRepresentation, &st) == 0 && st.st_size > 65536) {
            flags = O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW;
        }
        int fd = open(kVoiceAnswerLogPath.fileSystemRepresentation, flags, 0644);
        if (fd < 0) return;
        (void)write(fd, bytes.bytes, bytes.length);
        fchmod(fd, 0644);
        close(fd);
    }
}

static NSString *SMSRelaySafeFileCaller(NSString *caller) {
    NSMutableString *out = [NSMutableString string];
    for (NSUInteger i = 0; i < caller.length && out.length < 15; i++) {
        unichar c = [caller characterAtIndex:i];
        if (c >= '0' && c <= '9') [out appendFormat:@"%C", c];
    }
    return out.length >= 4 ? out : @"0000";
}

static void SMSRelayStopRecording(NSString *reason) {
    if (gSMSRelayPollTimer != nil) {
        dispatch_source_cancel(gSMSRelayPollTimer);
        gSMSRelayPollTimer = nil;
    }
    if (gSMSRelayActiveRecorder != nil) {
        if (gSMSRelayActiveRecorder.isRecording) {
            [gSMSRelayActiveRecorder stop];
        }
        gSMSRelayActiveRecorder = nil;
        struct stat st;
        long long fileSize = 0;
        if (gSMSRelayActiveRecordPath != nil &&
            stat(gSMSRelayActiveRecordPath.fileSystemRepresentation, &st) == 0) {
            fileSize = (long long)st.st_size;
            chmod(gSMSRelayActiveRecordPath.fileSystemRepresentation, 0644);
        }
        SMSRelayAppendDiag(@"record_stop", [NSString stringWithFormat:@"reason=%@ bytes=%lld", reason ?: @"done", fileSize]);
        gSMSRelayActiveRecordPath = nil;
    }
    AVAudioSession *session = [AVAudioSession sharedInstance];
    [session overrideOutputAudioPort:AVAudioSessionPortOverrideNone error:nil];
}

static BOOL SMSRelayHasActiveCall(void) {
    Class centerClass = objc_getClass("TUCallCenter");
    if (!centerClass) return NO;
    SEL sharedSel = sel_registerName("sharedInstance");
    if (![centerClass respondsToSelector:sharedSel]) return NO;
    id center = ((id (*)(id, SEL))objc_msgSend)(centerClass, sharedSel);
    if (!center) return NO;
    SEL currentCallsSel = sel_registerName("currentCalls");
    if ([center respondsToSelector:currentCallsSel]) {
        id calls = ((id (*)(id, SEL))objc_msgSend)(center, currentCallsSel);
        if ([calls isKindOfClass:[NSArray class]] && [(NSArray *)calls count] > 0) {
            return YES;
        }
    }
    SEL incomingSel = sel_registerName("incomingCall");
    if ([center respondsToSelector:incomingSel]) {
        id inc = ((id (*)(id, SEL))objc_msgSend)(center, incomingSel);
        if (inc != nil) return YES;
    }
    return NO;
}

static void SMSRelayStartSpeakerRecording(NSString *caller, NSUInteger sessionSeq) {
    if (sessionSeq != gSMSRelaySessionSeq) return;
    SMSRelayStopRecording(@"restart");

    NSFileManager *fm = [NSFileManager defaultManager];
    NSError *dirErr = nil;
    [fm createDirectoryAtPath:kVoiceRecordingsDir
  withIntermediateDirectories:YES
                   attributes:@{NSFilePosixPermissions: @(0755)}
                        error:&dirErr];
    if (dirErr != nil) {
        SMSRelayAppendDiag(@"record_dir_err", [NSString stringWithFormat:@"code=%ld", (long)dirErr.code]);
        return;
    }

    AVAudioSession *session = [AVAudioSession sharedInstance];
    NSError *catErr = nil;
    BOOL catOK = [session setCategory:AVAudioSessionCategoryPlayAndRecord
                          withOptions:(AVAudioSessionCategoryOptionDefaultToSpeaker |
                                       AVAudioSessionCategoryOptionMixWithOthers |
                                       AVAudioSessionCategoryOptionAllowBluetooth)
                                error:&catErr];
    NSError *actErr = nil;
    BOOL actOK = [session setActive:YES error:&actErr];
    NSError *spkErr = nil;
    BOOL spkOK = [session overrideOutputAudioPort:AVAudioSessionPortOverrideSpeaker error:&spkErr];
    SMSRelayAppendDiag(@"audio_session", [NSString stringWithFormat:@"cat=%d(%ld) act=%d(%ld) spk=%d(%ld)",
        catOK, (long)catErr.code, actOK, (long)actErr.code, spkOK, (long)spkErr.code]);

    long long ts = (long long)[[NSDate date] timeIntervalSince1970];
    NSString *safeCaller = SMSRelaySafeFileCaller(caller);
    NSString *fileName = [NSString stringWithFormat:@"voice_%@_%lld.wav", safeCaller, ts];
    NSString *filePath = [kVoiceRecordingsDir stringByAppendingPathComponent:fileName];
    NSURL *fileURL = [NSURL fileURLWithPath:filePath];

    NSDictionary *settings = @{
        AVFormatIDKey: @(kAudioFormatLinearPCM),
        AVSampleRateKey: @(16000.0),
        AVNumberOfChannelsKey: @(1),
        AVLinearPCMBitDepthKey: @(16),
        AVLinearPCMIsBigEndianKey: @(NO),
        AVLinearPCMIsFloatKey: @(NO),
    };
    NSError *recErr = nil;
    AVAudioRecorder *recorder = [[AVAudioRecorder alloc] initWithURL:fileURL settings:settings error:&recErr];
    if (recorder == nil || recErr != nil) {
        SMSRelayAppendDiag(@"recorder_init_err", [NSString stringWithFormat:@"code=%ld", (long)recErr.code]);
        return;
    }
    recorder.meteringEnabled = YES;
    BOOL prepared = [recorder prepareToRecord];
    BOOL started = prepared && [recorder record];
    SMSRelayAppendDiag(@"record_start", [NSString stringWithFormat:@"prep=%d start=%d", prepared, started]);
    if (!started) return;

    gSMSRelayActiveRecorder = recorder;
    gSMSRelayActiveRecordPath = filePath;

    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
    dispatch_source_set_timer(timer,
                              dispatch_time(DISPATCH_TIME_NOW, (int64_t)(2 * NSEC_PER_SEC)),
                              (uint64_t)(2 * NSEC_PER_SEC),
                              (uint64_t)(500 * NSEC_PER_MSEC));
    dispatch_source_set_event_handler(timer, ^{
        if (sessionSeq != gSMSRelaySessionSeq) {
            SMSRelayStopRecording(@"superseded");
            return;
        }
        if (!SMSRelayHasActiveCall()) {
            SMSRelayStopRecording(@"call_ended");
        }
    });
    gSMSRelayPollTimer = timer;
    dispatch_resume(timer);
}

static NSDictionary *SMSRelayLoadCachedVoicePolicy(void) {
    NSData *data = [NSData dataWithContentsOfFile:kVoicePolicyCachePath];
    if (data.length == 0 || data.length > 8192) return nil;
    id plist = [NSPropertyListSerialization propertyListWithData:data
                                                         options:NSPropertyListImmutable
                                                          format:nil
                                                           error:nil];
    return [plist isKindOfClass:[NSDictionary class]] ? (NSDictionary *)plist : nil;
}

static NSString *SMSRelayDigitsOnly(NSString *raw) {
    NSMutableString *out = [NSMutableString string];
    for (NSUInteger i = 0; i < raw.length; i++) {
        unichar c = [raw characterAtIndex:i];
        if ((c >= '0' && c <= '9') || c == '+') [out appendFormat:@"%C", c];
    }
    return out;
}

static BOOL SMSRelayPolicyShouldAnswerCaller(NSDictionary *policy, NSString *caller) {
    if (![policy[@"enabled"] boolValue]) return NO;
    NSString *mode = [policy[@"mode"] isKindOfClass:[NSString class]] ? policy[@"mode"] : @"window";
    if ([mode isEqualToString:@"off"]) return NO;
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];
    long long expiresEpoch = [policy[@"window_expires_epoch"] longLongValue];
    BOOL windowActive = expiresEpoch > (long long)now;
    if ([mode isEqualToString:@"window"]) {
        if (!windowActive) return NO;
        return YES;
    }
    if ([mode isEqualToString:@"hybrid"] && windowActive) {
        return YES;
    }
    if (![mode isEqualToString:@"always"] && ![mode isEqualToString:@"hybrid"]) {
        return NO;
    }
    NSString *cleaned = [caller stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (cleaned.length == 0) {
        return [policy[@"allow_unknown_callers"] boolValue];
    }
    NSArray *prefixes = [policy[@"caller_prefixes"] isKindOfClass:[NSArray class]] ? policy[@"caller_prefixes"] : @[];
    if (prefixes.count == 0) return YES;
    NSString *digits = SMSRelayDigitsOnly(cleaned);
    for (id item in prefixes) {
        if (![item isKindOfClass:[NSString class]]) continue;
        NSString *prefix = [(NSString *)item stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
        if (prefix.length > 0 && ([digits hasPrefix:prefix] || [cleaned hasPrefix:prefix])) {
            return YES;
        }
    }
    return NO;
}

static id SMSRelayFetchIncomingCall(void) {
    Class centerClass = objc_getClass("TUCallCenter");
    if (!centerClass) return nil;
    SEL sharedSel = sel_registerName("sharedInstance");
    if (![centerClass respondsToSelector:sharedSel]) return nil;
    id center = ((id (*)(id, SEL))objc_msgSend)(centerClass, sharedSel);
    if (!center) return nil;
    SEL incomingSel = sel_registerName("incomingCall");
    if (![center respondsToSelector:incomingSel]) return nil;
    return ((id (*)(id, SEL))objc_msgSend)(center, incomingSel);
}

static NSString *SMSRelayExtractCallerFromCall(id call) {
    if (!call) return @"";
    SEL handleSel = sel_registerName("handle");
    if ([call respondsToSelector:handleSel]) {
        id handle = ((id (*)(id, SEL))objc_msgSend)(call, handleSel);
        SEL valueSel = sel_registerName("value");
        if (handle && [handle respondsToSelector:valueSel]) {
            id val = ((id (*)(id, SEL))objc_msgSend)(handle, valueSel);
            if ([val isKindOfClass:[NSString class]] && ((NSString *)val).length > 0) return val;
        }
    }
    SEL displaySel = sel_registerName("displayName");
    if ([call respondsToSelector:displaySel]) {
        id val = ((id (*)(id, SEL))objc_msgSend)(call, displaySel);
        if ([val isKindOfClass:[NSString class]]) return val;
    }
    return @"";
}

static void SMSRelayAnswerCall(id viewController, id call) {
    Class centerClass = objc_getClass("TUCallCenter");
    SEL sharedSel = sel_registerName("sharedInstance");
    SEL answerSel = sel_registerName("answerCall:");
    if (centerClass && [centerClass respondsToSelector:sharedSel]) {
        id center = ((id (*)(id, SEL))objc_msgSend)(centerClass, sharedSel);
        if (center && call && [center respondsToSelector:answerSel]) {
            ((void (*)(id, SEL, id))objc_msgSend)(center, answerSel, call);
            return;
        }
    }
    SEL barSel = sel_registerName("bottomBar");
    SEL actionSel = sel_registerName("bottomBarActionPerformed:withCompletionState:fromBar:");
    if (viewController && [viewController respondsToSelector:barSel] && [viewController respondsToSelector:actionSel]) {
        id bar = ((id (*)(id, SEL))objc_msgSend)(viewController, barSel);
        ((void (*)(id, SEL, long long, long long, id))objc_msgSend)(viewController, actionSel, 1, 1, bar);
    }
}

static void SMSRelayHangupCall(id viewController, id call) {
    Class centerClass = objc_getClass("TUCallCenter");
    SEL sharedSel = sel_registerName("sharedInstance");
    SEL disconnectSel = sel_registerName("disconnectCall:");
    SEL currentCallsSel = sel_registerName("currentCalls");
    if (centerClass && [centerClass respondsToSelector:sharedSel]) {
        id center = ((id (*)(id, SEL))objc_msgSend)(centerClass, sharedSel);
        if (center) {
            if ([center respondsToSelector:currentCallsSel] && [center respondsToSelector:disconnectSel]) {
                id currentCalls = ((id (*)(id, SEL))objc_msgSend)(center, currentCallsSel);
                if ([currentCalls isKindOfClass:[NSArray class]]) {
                    NSArray *calls = (NSArray *)currentCalls;
                    if (calls.count == 0) return;
                    if (call != nil && [calls containsObject:call]) {
                        ((void (*)(id, SEL, id))objc_msgSend)(center, disconnectSel, call);
                        return;
                    }
                    // Never disconnect unrelated concurrent calls; only match our target call.
                    if (call != nil) {
                        SEL uuidSel = sel_registerName("callUUID");
                        id targetUUID = [call respondsToSelector:uuidSel] ? ((id (*)(id, SEL))objc_msgSend)(call, uuidSel) : nil;
                        for (id active in calls) {
                            if (targetUUID != nil && [active respondsToSelector:uuidSel]) {
                                id activeUUID = ((id (*)(id, SEL))objc_msgSend)(active, uuidSel);
                                if ([targetUUID isEqual:activeUUID]) {
                                    ((void (*)(id, SEL, id))objc_msgSend)(center, disconnectSel, active);
                                    return;
                                }
                            }
                        }
                        return;
                    }
                }
            } else if (call != nil && [center respondsToSelector:disconnectSel]) {
                ((void (*)(id, SEL, id))objc_msgSend)(center, disconnectSel, call);
                return;
            }
            if (call == nil && [center respondsToSelector:currentCallsSel]) {
                id currentCalls = ((id (*)(id, SEL))objc_msgSend)(center, currentCallsSel);
                if (![currentCalls isKindOfClass:[NSArray class]] || [(NSArray *)currentCalls count] == 0) {
                    return;
                }
            }
        }
    }
    SEL barSel = sel_registerName("bottomBar");
    SEL actionSel = sel_registerName("bottomBarActionPerformed:withCompletionState:fromBar:");
    if (viewController && [viewController respondsToSelector:barSel] && [viewController respondsToSelector:actionSel]) {
        id bar = ((id (*)(id, SEL))objc_msgSend)(viewController, barSel);
        ((void (*)(id, SEL, long long, long long, id))objc_msgSend)(viewController, actionSel, 9, 1, bar);
    }
}

static void SMSRelayCallViewDidLoad(id selfObj, SEL _cmd) {
    if (SMSRelayOrigCallViewDidLoad != NULL) {
        SMSRelayOrigCallViewDidLoad(selfObj, _cmd);
    }
    @autoreleasepool {
        NSDictionary *policy = SMSRelayLoadCachedVoicePolicy();
        if (policy == nil) return;
        id incomingCall = SMSRelayFetchIncomingCall();
        if (incomingCall == nil) return;
        NSString *caller = SMSRelayExtractCallerFromCall(incomingCall);
        if (!SMSRelayPolicyShouldAnswerCaller(policy, caller)) return;

        NSInteger delaySec = [policy[@"answer_delay_seconds"] integerValue];
        if (delaySec < 0) delaySec = 0;
        if (delaySec > 15) delaySec = 15;
        NSInteger maxRecSec = [policy[@"max_record_seconds"] integerValue];
        if (maxRecSec < 10) maxRecSec = 30;
        if (maxRecSec > 90) maxRecSec = 90;
        BOOL autoHangup = [policy[@"auto_hangup"] boolValue];

        os_log_info(SMSRelayAnswerLog(), "voice_auto_answer_scheduled delay=%{public}ld max_rec=%{public}ld", (long)delaySec, (long)maxRecSec);
        SMSRelayAppendDiag(@"answer_scheduled", [NSString stringWithFormat:@"delay=%ld max_rec=%ld hangup=%d", (long)delaySec, (long)maxRecSec, autoHangup]);
        gSMSRelaySessionSeq += 1;
        NSUInteger sessionSeq = gSMSRelaySessionSeq;
        __weak id weakVC = selfObj;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delaySec * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            if (sessionSeq != gSMSRelaySessionSeq) return;
            id liveCall = SMSRelayFetchIncomingCall();
            if (liveCall == nil) {
                SMSRelayAppendDiag(@"answer_skipped", @"caller_ended");
                return;
            }
            SMSRelayAnswerCall(weakVC, liveCall);
            SMSRelayAppendDiag(@"answer_invoked", [NSString stringWithFormat:@"live=%d", liveCall != nil]);
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(800 * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
                if (sessionSeq != gSMSRelaySessionSeq || !SMSRelayHasActiveCall()) {
                    SMSRelayAppendDiag(@"record_skipped", @"not_active");
                    return;
                }
                SMSRelayStartSpeakerRecording(caller, sessionSeq);
            });
            if (autoHangup) {
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(maxRecSec * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                    if (sessionSeq != gSMSRelaySessionSeq) return;
                    if (!SMSRelayHasActiveCall()) {
                        SMSRelayStopRecording(@"call_already_ended");
                        return;
                    }
                    SMSRelayStopRecording(@"timeout");
                    SMSRelayHangupCall(weakVC, liveCall);
                    SMSRelayAppendDiag(@"hangup_invoked", [NSString stringWithFormat:@"max_rec=%ld", (long)maxRecSec]);
                });
            }
        });
    }
}

__attribute__((constructor)) static void SMSRelayInstallVoiceAnswerHook(void) {
    @autoreleasepool {
        if (![NSProcessInfo.processInfo.processName isEqualToString:@"InCallService"]) {
            return;
        }
        Class vcClass = objc_getClass("PHAudioCallViewController");
        if (vcClass == Nil) {
            // PhoneUI is loaded lazily by InCallService on iOS 12; load it before resolving the class.
            dlopen("/System/Library/PrivateFrameworks/PhoneUI.framework/PhoneUI", RTLD_LAZY | RTLD_GLOBAL);
            vcClass = objc_getClass("PHAudioCallViewController");
        }
        if (vcClass == Nil) {
            dlopen("/System/Library/PrivateFrameworks/TelephonyUI.framework/TelephonyUI", RTLD_LAZY | RTLD_GLOBAL);
            vcClass = objc_getClass("PHAudioCallViewController");
        }
        SEL sel = sel_registerName("viewDidLoad");
        if (!vcClass || class_getInstanceMethod(vcClass, sel) == NULL) {
            os_log_error(SMSRelayAnswerLog(), "PHAudioCallViewController unavailable");
            return;
        }
        SMSRelayHookMessageFn hook = (SMSRelayHookMessageFn)dlsym(RTLD_DEFAULT, "MSHookMessageEx");
        if (hook == NULL) {
            void *lib = dlopen("/usr/lib/libsubstrate.dylib", RTLD_NOW | RTLD_GLOBAL);
            if (lib != NULL) hook = (SMSRelayHookMessageFn)dlsym(lib, "MSHookMessageEx");
        }
        if (hook == NULL) {
            void *lib = dlopen("/usr/lib/libsubstitute.dylib", RTLD_NOW | RTLD_GLOBAL);
            if (lib != NULL) hook = (SMSRelayHookMessageFn)dlsym(lib, "MSHookMessageEx");
        }
        if (hook == NULL) {
            os_log_error(SMSRelayAnswerLog(), "Substrate hook API unavailable");
            return;
        }
        hook(vcClass, sel, (IMP)SMSRelayCallViewDidLoad, (IMP *)&SMSRelayOrigCallViewDidLoad);
        os_log_info(SMSRelayAnswerLog(), "InCallService voice auto-answer hook installed");
    }
}
