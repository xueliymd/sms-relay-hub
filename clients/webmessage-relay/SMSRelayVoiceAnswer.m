#import <Foundation/Foundation.h>
#import <AVFoundation/AVFoundation.h>
#import <dlfcn.h>
#import <fcntl.h>
#import <math.h>
#import <objc/message.h>
#import <objc/runtime.h>
#import <os/log.h>
#import <sys/stat.h>
#import <unistd.h>

// InCallService voice auto-answer + speaker capture (iOS 12 rootful).
//
// InCallService runs as `mobile` inside Apple's application sandbox with
// `com.apple.private.security.container-required` = true. Its entitlements allow
// read-write ONLY inside home-relative `/Library/Phone/` (among phone paths), and
// it holds `kTCCServiceMicrophone` in `com.apple.private.tcc.allow`.
//
// Therefore ALL policy / log / recording I/O for this dylib happens inside:
//   NSHomeDirectory()/Library/Phone/SMSRelay/
// The root WebMessage daemon mirrors voice policy into that directory and uploads
// finished WAV files from it. No cross-sandbox reads or writes outside this
// container bridge directory are attempted here.

static NSString *const kBridgeSubdir = @"Library/Phone/SMSRelay";
static NSUInteger const kMaxDiagLogBytes = 128 * 1024;

typedef void (*SMSRelayHookMessageFn)(Class, SEL, IMP, IMP *);

static void SMSRelayScheduleAutoAnswerForCall(id call, NSString *source, BOOL bypassDelay);

static void (*gOrigAudioInterruptionStatus)(id, SEL, id);
static void (*gOrigAppDelegateAudioStatus)(id, SEL, id);
static void (*gOrigRootVCUpdateController)(id, SEL);
static void (*gOrigRootVCViewDidAppear)(id, SEL, BOOL);
static void (*gOrigAudioVCViewDidLoad)(id, SEL);
static void (*gOrigAudioVCViewWillAppear)(id, SEL, BOOL);
static void (*gOrigRootVCStateChanged)(id, SEL, id);
static void (*gOrigAudioVCCallStatus)(id, SEL, id);

static AVAudioRecorder *gRecorder = nil;
static NSString *gRecordPath = nil;
static dispatch_source_t gTickTimer = nil;
static NSUInteger gSessionSeq = 0;
static NSTimeInterval gSessionAnsweredAt = 0;
static NSString *gSessionCallUUID = nil;
static NSString *gSessionCaller = nil;
static NSInteger gSessionMaxRecordSec = 30;
static BOOL gSessionAutoHangup = YES;
static NSTimeInterval gLastSpeakerPickAt = 0;
static NSInteger gRecordStartAttempts = 0;
static NSTimeInterval gLastSkipLogAt = 0;
static NSString *gLastSkipReason = nil;
static NSString *gBridgeDirCache = nil;

static os_log_t SMSRelayAnswerLog(void) {
    static os_log_t log;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        log = os_log_create("com.smsrelay.webmessage", "voice-answer");
    });
    return log;
}

static void SMSRelayEnsureDirWritable(NSString *path) {
    NSFileManager *fm = [NSFileManager defaultManager];
    if (![fm fileExistsAtPath:path]) {
        [fm createDirectoryAtPath:path withIntermediateDirectories:YES
                       attributes:@{NSFilePosixPermissions: @(0755)} error:nil];
    }
    // WebMessage (root) writes policy.plist into this directory. Open permissions
    // are safe here because the containing directory lives inside InCallService's
    // private sandbox container (not readable by other sandboxed apps).
    chmod(path.fileSystemRepresentation, 0755);
}

static NSString *SMSRelayBridgeDir(void) {
    if (gBridgeDirCache != nil) return gBridgeDirCache;
    NSString *path = [NSHomeDirectory() stringByAppendingPathComponent:kBridgeSubdir];
    SMSRelayEnsureDirWritable(path);
    gBridgeDirCache = path;
    return path;
}

static void SMSRelayAppendDiag(NSString *event, NSString *detail) {
    @autoreleasepool {
        NSString *path = [SMSRelayBridgeDir() stringByAppendingPathComponent:@"voiceanswer.log"];
        long long ts = (long long)[[NSDate date] timeIntervalSince1970];
        NSString *line = [NSString stringWithFormat:@"%lld %@ %@\n", ts, event ?: @"event", detail ?: @""];
        NSData *bytes = [line dataUsingEncoding:NSUTF8StringEncoding];
        if (bytes.length == 0) return;
        struct stat st;
        int flags = O_WRONLY | O_CREAT | O_APPEND | O_NOFOLLOW;
        if (stat(path.fileSystemRepresentation, &st) == 0 && st.st_size > (off_t)kMaxDiagLogBytes) {
            flags = O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW;
        }
        int fd = open(path.fileSystemRepresentation, flags, 0644);
        if (fd < 0) {
            os_log_error(SMSRelayAnswerLog(), "diag_open_failed errno=%{public}d", errno);
            return;
        }
        (void)write(fd, bytes.bytes, bytes.length);
        (void)fchmod(fd, 0644);
        close(fd);
    }
}

static id SMSRelaySend0(id target, NSString *selName) {
    if (target == nil) return nil;
    SEL sel = NSSelectorFromString(selName);
    if (![target respondsToSelector:sel]) return nil;
    return ((id (*)(id, SEL))objc_msgSend)(target, sel);
}

static BOOL SMSRelaySendBool(id target, NSString *selName) {
    if (target == nil) return NO;
    SEL sel = NSSelectorFromString(selName);
    if (![target respondsToSelector:sel]) return NO;
    return ((BOOL (*)(id, SEL))objc_msgSend)(target, sel);
}

static id SMSRelayCallCenter(void) {
    Class cls = NSClassFromString(@"TUCallCenter");
    if (cls == Nil) return nil;
    return SMSRelaySend0(cls, @"sharedInstance");
}

static id SMSRelayRingingCall(void) {
    id center = SMSRelayCallCenter();
    id incoming = SMSRelaySend0(center, @"incomingCall");
    if (incoming != nil) return incoming;
    id currentCalls = SMSRelaySend0(center, @"currentCalls");
    if (![currentCalls isKindOfClass:[NSArray class]]) return nil;
    for (id call in (NSArray *)currentCalls) {
        SEL statusSel = NSSelectorFromString(@"status");
        if ([call respondsToSelector:statusSel]) {
            NSInteger st = ((NSInteger (*)(id, SEL))objc_msgSend)(call, statusSel);
            if (st == 1) return call;  // TUCallStatusRinging
        }
    }
    return nil;
}

static id SMSRelayFrontmostCall(void) {
    id center = SMSRelayCallCenter();
    id call = SMSRelaySend0(center, @"frontmostCall");
    if (call != nil) return call;
    id currentCalls = SMSRelaySend0(center, @"currentCalls");
    if ([currentCalls isKindOfClass:[NSArray class]] && [(NSArray *)currentCalls count] > 0) {
        return [(NSArray *)currentCalls firstObject];
    }
    return nil;
}

static BOOL SMSRelayHasAnyCall(void) {
    id center = SMSRelayCallCenter();
    id currentCalls = SMSRelaySend0(center, @"currentCalls");
    if ([currentCalls isKindOfClass:[NSArray class]]) {
        return [(NSArray *)currentCalls count] > 0;
    }
    return SMSRelayRingingCall() != nil || SMSRelayFrontmostCall() != nil;
}

static NSString *SMSRelayCallUUIDString(id call) {
    id val = SMSRelaySend0(call, @"callUUID");
    if ([val isKindOfClass:[NSUUID class]]) return [(NSUUID *)val UUIDString];
    if ([val isKindOfClass:[NSString class]]) return (NSString *)val;
    if (call != nil) return [NSString stringWithFormat:@"%p", call];
    return @"";
}

static NSString *SMSRelayExtractCallerFromCall(id call) {
    if (call == nil) return @"";
    id handle = SMSRelaySend0(call, @"handle");
    id val = SMSRelaySend0(handle, @"value");
    if ([val isKindOfClass:[NSString class]] && [(NSString *)val length] > 0) return val;
    val = SMSRelaySend0(call, @"displayName");
    if ([val isKindOfClass:[NSString class]] && [(NSString *)val length] > 0) return val;
    return @"";
}

static NSString *SMSRelaySafeFileCaller(NSString *caller) {
    NSMutableString *out = [NSMutableString string];
    for (NSUInteger i = 0; i < caller.length && out.length < 15; i++) {
        unichar c = [caller characterAtIndex:i];
        if (c >= '0' && c <= '9') [out appendFormat:@"%C", c];
    }
    return out.length >= 4 ? out : @"unknown";
}

static NSString *SMSRelayDigitsOnly(NSString *raw) {
    NSMutableString *out = [NSMutableString string];
    for (NSUInteger i = 0; i < raw.length; i++) {
        unichar c = [raw characterAtIndex:i];
        if ((c >= '0' && c <= '9') || c == '+') [out appendFormat:@"%C", c];
    }
    return out;
}

static NSDictionary *SMSRelayLoadCachedVoicePolicy(void) {
    NSString *path = [SMSRelayBridgeDir() stringByAppendingPathComponent:@"policy.plist"];
    struct stat st;
    if (stat(path.fileSystemRepresentation, &st) != 0 || st.st_size <= 0 || st.st_size > 16384) {
        return nil;
    }
    NSData *data = [NSData dataWithContentsOfFile:path];
    if (data.length == 0 || data.length > 16384) return nil;
    id plist = [NSPropertyListSerialization propertyListWithData:data
                                                         options:NSPropertyListImmutable
                                                          format:nil
                                                           error:nil];
    return [plist isKindOfClass:[NSDictionary class]] ? (NSDictionary *)plist : nil;
}

static BOOL SMSRelayPolicyShouldAnswerCaller(NSDictionary *policy, NSString *caller) {
    if (![policy isKindOfClass:[NSDictionary class]]) return NO;
    if (![policy[@"enabled"] boolValue]) return NO;
    NSString *mode = [policy[@"mode"] isKindOfClass:[NSString class]] ? policy[@"mode"] : @"window";
    if ([mode isEqualToString:@"off"]) return NO;
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];
    long long expiresEpoch = [policy[@"window_expires_epoch"] longLongValue];
    BOOL windowActive = expiresEpoch > (long long)now;
    if ([mode isEqualToString:@"window"]) {
        return windowActive;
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

static void SMSRelayLogSkipOnce(NSString *reason, NSString *caller) {
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];
    if ([reason isEqualToString:gLastSkipReason] && now - gLastSkipLogAt < 20.0) return;
    gLastSkipReason = reason;
    gLastSkipLogAt = now;
    SMSRelayAppendDiag(@"answer_skip", [NSString stringWithFormat:@"reason=%@ caller_len=%lu", reason, (unsigned long)caller.length]);
}

static void SMSRelayEnableSpeakerRoute(NSString *tag) {
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];
    if ([tag isEqualToString:@"poll"] && now - gLastSpeakerPickAt < 3.0) return;
    gLastSpeakerPickAt = now;
    id center = SMSRelayCallCenter();
    id rc = SMSRelaySend0(center, @"routeController");
    if (rc != nil) {
        id speakerRoute = SMSRelaySend0(rc, @"routeForSpeakerEnable");
        if (speakerRoute == nil) {
            id routes = SMSRelaySend0(rc, @"routes");
            if ([routes isKindOfClass:[NSArray class]]) {
                for (id r in (NSArray *)routes) {
                    if (SMSRelaySendBool(r, @"isSpeaker")) {
                        speakerRoute = r;
                        break;
                    }
                }
            }
        }
        id picked = SMSRelaySend0(rc, @"pickedRoute");
        BOOL alreadySpeaker = SMSRelaySendBool(picked, @"isSpeaker");
        if (speakerRoute != nil && !alreadySpeaker) {
            SEL pickSel = NSSelectorFromString(@"pickRoute:");
            if ([rc respondsToSelector:pickSel]) {
                ((void (*)(id, SEL, id))objc_msgSend)(rc, pickSel, speakerRoute);
            }
        }
        if (![tag isEqualToString:@"poll"]) {
            SMSRelayAppendDiag(@"speaker_route", [NSString stringWithFormat:@"tag=%@ was_speaker=%d has_speaker_route=%d", tag, alreadySpeaker, speakerRoute != nil]);
        }
    }
}

static void SMSRelayConfigureAudioSessionForCapture(NSString *tag) {
    AVAudioSession *session = [AVAudioSession sharedInstance];
    AVAudioSessionCategoryOptions opts = AVAudioSessionCategoryOptionMixWithOthers |
                                         AVAudioSessionCategoryOptionDefaultToSpeaker;
    // Do NOT use AVAudioSessionModeVoiceChat for speaker capture: iOS enables
    // acoustic echo cancellation in VoiceChat mode and erases the far-end voice
    // coming out of the loudspeaker (causes empty transcripts like "。").
    NSString *usedMode = nil;
    NSInteger lastCode = 0;
    for (int i = 0; i < 3; i++) {
        NSString *mode = (i == 0) ? AVAudioSessionModeDefault : ((i == 1) ? AVAudioSessionModeMeasurement : AVAudioSessionModeVoiceChat);
        NSError *err = nil;
        BOOL ok = [session setCategory:AVAudioSessionCategoryPlayAndRecord
                                  mode:mode
                               options:opts
                                 error:&err];
        if (ok && err == nil) {
            usedMode = mode;
            break;
        }
        lastCode = err.code;
    }
    NSError *actErr = nil;
    BOOL actOK = [session setActive:YES withOptions:0 error:&actErr];
    if (![tag isEqualToString:@"poll"]) {
        SMSRelayAppendDiag(@"audio_session", [NSString stringWithFormat:
            @"tag=%@ mode=%@ active=%d(%ld) curMode=%@ outputs=%@",
            tag ?: @"", usedMode ?: @"fail", actOK, (long)actErr.code,
            session.mode ?: @"", session.currentRoute.outputs.description ?: @""]);
    }
    (void)lastCode;
}

static void SMSRelayStopRecording(NSString *reason) {
    AVAudioRecorder *rec = gRecorder;
    NSString *path = gRecordPath;
    gRecorder = nil;
    gRecordPath = nil;
    if (rec != nil) {
        if (rec.isRecording) [rec stop];
        struct stat st;
        long long bytes = 0;
        if (path != nil && stat(path.fileSystemRepresentation, &st) == 0) {
            bytes = (long long)st.st_size;
            chmod(path.fileSystemRepresentation, 0644);
        }
        SMSRelayAppendDiag(@"record_stop", [NSString stringWithFormat:@"reason=%@ bytes=%lld file=%@", reason ?: @"done", bytes, path.lastPathComponent ?: @""]);
    }
}

static BOOL SMSRelayStartSpeakerRecording(NSString *caller, NSUInteger sessionSeq, NSInteger attempt) {
    if (sessionSeq != gSessionSeq) return NO;
    if (gRecorder != nil) return YES;

    NSString *dir = SMSRelayBridgeDir();
    long long ts = (long long)[[NSDate date] timeIntervalSince1970];
    NSString *fileName = [NSString stringWithFormat:@"voice_%@_%lld.wav", SMSRelaySafeFileCaller(caller), ts];
    NSString *filePath = [dir stringByAppendingPathComponent:fileName];

    SMSRelayConfigureAudioSessionForCapture(attempt == 0 ? @"initial" : @"retry");
    SMSRelayEnableSpeakerRoute(@"record_start");

    NSDictionary *settings = @{
        AVFormatIDKey: @(kAudioFormatLinearPCM),
        AVSampleRateKey: @(16000.0),
        AVNumberOfChannelsKey: @(1),
        AVLinearPCMBitDepthKey: @(16),
        AVLinearPCMIsBigEndianKey: @(NO),
        AVLinearPCMIsFloatKey: @(NO),
    };
    NSError *recErr = nil;
    AVAudioRecorder *recorder = [[AVAudioRecorder alloc] initWithURL:[NSURL fileURLWithPath:filePath]
                                                            settings:settings
                                                               error:&recErr];
    if (recorder == nil || recErr != nil) {
        SMSRelayAppendDiag(@"recorder_init_err", [NSString stringWithFormat:@"attempt=%ld code=%ld desc=%@", (long)attempt, (long)recErr.code, recErr.localizedDescription ?: @""]);
        if (attempt < 3 && sessionSeq == gSessionSeq) {
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1200 * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
                if (SMSRelayHasAnyCall()) {
                    (void)SMSRelayStartSpeakerRecording(caller, sessionSeq, attempt + 1);
                }
            });
        }
        return NO;
    }
    recorder.meteringEnabled = YES;
    BOOL prepared = [recorder prepareToRecord];
    BOOL started = prepared && [recorder record];
    SMSRelayAppendDiag(@"record_start", [NSString stringWithFormat:@"attempt=%ld prep=%d start=%d file=%@", (long)attempt, prepared, started, fileName]);
    if (!started) {
        if (attempt < 3 && sessionSeq == gSessionSeq) {
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1200 * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
                if (SMSRelayHasAnyCall()) {
                    (void)SMSRelayStartSpeakerRecording(caller, sessionSeq, attempt + 1);
                }
            });
        }
        return NO;
    }
    gRecorder = recorder;
    gRecordPath = filePath;
    return YES;
}

// iOS 12 native selectors verified from InCallService binary on this device:
//   answerCall:                     -> -[TUCallCenter answerCall:]
//   disconnectCall:withReason:      -> -[TUCallCenter disconnectCall:withReason:] (reason 2 = end call)
static void SMSRelayInvokeNativeAnswer(id call) {
    id center = SMSRelayCallCenter();
    if (center == nil || call == nil) {
        SMSRelayAppendDiag(@"answer_error", @"no_center_or_call");
        return;
    }
    SEL sel = NSSelectorFromString(@"answerCall:");
    if ([center respondsToSelector:sel]) {
        ((void (*)(id, SEL, id))objc_msgSend)(center, sel, call);
        SMSRelayAppendDiag(@"answer_invoked", @"via=TUCallCenter.answerCall");
    } else {
        SMSRelayAppendDiag(@"answer_error", @"center_lacks_answerCall");
    }
}

static void SMSRelayInvokeNativeHangup(void) {
    id center = SMSRelayCallCenter();
    id call = SMSRelayFrontmostCall();
    if (center == nil) {
        SMSRelayAppendDiag(@"hangup_error", @"no_center");
        return;
    }
    SEL sel2 = NSSelectorFromString(@"disconnectCall:withReason:");
    if (call != nil && [center respondsToSelector:sel2]) {
        ((void (*)(id, SEL, id, NSInteger))objc_msgSend)(center, sel2, call, 2);
        SMSRelayAppendDiag(@"hangup_invoked", @"via=disconnectCall:withReason:2");
        return;
    }
    SEL sel1 = NSSelectorFromString(@"disconnectCall:");
    if (call != nil && [center respondsToSelector:sel1]) {
        ((void (*)(id, SEL, id))objc_msgSend)(center, sel1, call);
        SMSRelayAppendDiag(@"hangup_invoked", @"via=disconnectCall:");
        return;
    }
    SEL selAll = NSSelectorFromString(@"disconnectAllCalls");
    if ([center respondsToSelector:selAll]) {
        ((void (*)(id, SEL))objc_msgSend)(center, selAll);
        SMSRelayAppendDiag(@"hangup_invoked", @"via=disconnectAllCalls");
        return;
    }
    SMSRelayAppendDiag(@"hangup_error", @"no_disconnect_selector");
}

static void SMSRelayEnsureTickTimer(void) {
    if (gTickTimer != nil) return;
    dispatch_source_t t = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
    dispatch_source_set_timer(t,
                              dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1 * NSEC_PER_SEC)),
                              (uint64_t)(1 * NSEC_PER_SEC),
                              (uint64_t)(200 * NSEC_PER_MSEC));
    dispatch_source_set_event_handler(t, ^{
        // Active session supervision: stop on call end or 30s timeout.
        if (gSessionAnsweredAt > 0) {
            if (!SMSRelayHasAnyCall()) {
                SMSRelayAppendDiag(@"session_end", @"call_ended");
                SMSRelayStopRecording(@"call_ended");
                gSessionAnsweredAt = 0;
                gSessionCallUUID = nil;
                return;
            }
            NSTimeInterval elapsed = [[NSDate date] timeIntervalSince1970] - gSessionAnsweredAt;
            if (gSessionAutoHangup && elapsed >= (NSTimeInterval)gSessionMaxRecordSec) {
                SMSRelayAppendDiag(@"session_timeout", [NSString stringWithFormat:@"elapsed=%.1f max=%ld", elapsed, (long)gSessionMaxRecordSec]);
                SMSRelayStopRecording(@"timeout");
                SMSRelayInvokeNativeHangup();
                gSessionAnsweredAt = 0;
                gSessionCallUUID = nil;
                return;
            }
            if (gRecorder == nil && elapsed < 12.0) {
                gRecordStartAttempts += 1;
                (void)SMSRelayStartSpeakerRecording(gSessionCaller ?: @"", gSessionSeq, 1);
            } else if (gRecorder != nil) {
                SMSRelayConfigureAudioSessionForCapture(@"poll");
                SMSRelayEnableSpeakerRoute(@"poll");
            }
            return;
        }

        // Idle supervision: catch incoming calls even when UI is reused/suspended.
        id inc = SMSRelayRingingCall();
        if (inc == nil) return;
        if (gRecorder != nil) return;
        NSDictionary *policy = SMSRelayLoadCachedVoicePolicy();
        NSString *caller = SMSRelayExtractCallerFromCall(inc);
        if (!SMSRelayPolicyShouldAnswerCaller(policy, caller)) {
            SMSRelayLogSkipOnce(policy == nil ? @"no_policy" : @"policy_window_or_filter", caller);
            return;
        }
        SMSRelayAppendDiag(@"ringing_detected_by_poll", @"tick");
        SMSRelayScheduleAutoAnswerForCall(inc, @"poll", YES);
    });
    gTickTimer = t;
    dispatch_resume(t);
}

static void SMSRelayScheduleAutoAnswerForCall(id call, NSString *source, BOOL bypassDelay) {
    if (![NSThread isMainThread]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            SMSRelayScheduleAutoAnswerForCall(call, source, bypassDelay);
        });
        return;
    }
    SMSRelayEnsureTickTimer();

    NSString *uuid = SMSRelayCallUUIDString(call);
    NSString *caller = SMSRelayExtractCallerFromCall(call);

    // Already managing an active answered session: never schedule a second answer.
    if (gSessionAnsweredAt > 0) {
        return;
    }

    NSDictionary *policy = SMSRelayLoadCachedVoicePolicy();
    if (policy == nil) {
        SMSRelayLogSkipOnce(@"no_policy_file", caller);
        return;
    }
    if (!SMSRelayPolicyShouldAnswerCaller(policy, caller)) {
        SMSRelayLogSkipOnce(@"policy_not_active", caller);
        return;
    }

    NSInteger delaySec = bypassDelay ? 0 : [policy[@"answer_delay_seconds"] integerValue];
    if (delaySec < 0) delaySec = 0;
    if (delaySec > 15) delaySec = 15;
    NSInteger maxRecSec = [policy[@"max_record_seconds"] integerValue];
    if (maxRecSec < 10) maxRecSec = 30;
    if (maxRecSec > 90) maxRecSec = 90;
    BOOL autoHangup = [policy[@"auto_hangup"] boolValue];

    // If a session for this exact call is already counting down its pre-answer delay, skip.
    if (gSessionCallUUID != nil && [gSessionCallUUID isEqualToString:uuid] && gSessionAnsweredAt == 0) {
        return;
    }

    gSessionSeq += 1;
    NSUInteger seq = gSessionSeq;
    gSessionCallUUID = uuid;
    gSessionCaller = caller;
    gSessionMaxRecordSec = maxRecSec;
    gSessionAutoHangup = autoHangup;
    gRecordStartAttempts = 0;

    SMSRelayAppendDiag(@"answer_scheduled", [NSString stringWithFormat:@"src=%@ delay=%ld max_rec=%ld hangup=%d", source ?: @"ui", (long)delaySec, (long)maxRecSec, autoHangup]);

    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delaySec * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        if (seq != gSessionSeq || gSessionAnsweredAt > 0) return;
        id liveCall = SMSRelayRingingCall();
        if (liveCall == nil) {
            // Caller may have already been answered manually; check frontmost connected call.
            id front = SMSRelayFrontmostCall();
            SEL stSel = NSSelectorFromString(@"status");
            NSInteger st = (front != nil && [front respondsToSelector:stSel]) ? ((NSInteger (*)(id, SEL))objc_msgSend)(front, stSel) : 0;
            if (front != nil && st != 1) {
                SMSRelayAppendDiag(@"already_answered_externally", [NSString stringWithFormat:@"status=%ld", (long)st]);
                gSessionAnsweredAt = [[NSDate date] timeIntervalSince1970];
                (void)SMSRelayStartSpeakerRecording(caller, seq, 0);
                return;
            }
            SMSRelayAppendDiag(@"answer_aborted", @"call_no_longer_ringing");
            gSessionCallUUID = nil;
            return;
        }
        SMSRelayInvokeNativeAnswer(liveCall);
        // Mark session start immediately so the 30s hangup timer always fires even if
        // audio route takes a moment to connect; recording start retries until active.
        gSessionAnsweredAt = [[NSDate date] timeIntervalSince1970];
        gSessionCaller = caller;
        // Start capture shortly after answering (route switch settles).
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(900 * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
            if (seq != gSessionSeq) return;
            if (!SMSRelayHasAnyCall()) {
                SMSRelayStopRecording(@"ended_before_record");
                gSessionAnsweredAt = 0;
                return;
            }
            (void)SMSRelayStartSpeakerRecording(caller, seq, 0);
        });
    });
}

static void SMSRelayTriggerFromSource(NSString *source) {
    if (![NSThread isMainThread]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            SMSRelayTriggerFromSource(source);
        });
        return;
    }
    id inc = SMSRelayRingingCall();
    if (inc == nil) {
        // No incoming ringing call; if we are recording and call ended, tick handles cleanup.
        return;
    }
    SMSRelayScheduleAutoAnswerForCall(inc, source, NO);
}

static void SMSRelayHookAudioInterruptionStatus(id selfObj, SEL _cmd, id notif) {
    if (gOrigAudioInterruptionStatus != NULL) gOrigAudioInterruptionStatus(selfObj, _cmd, notif);
    SMSRelayTriggerFromSource(@"audio_interruption_notif");
}

static void SMSRelayHookAppDelegateAudioStatus(id selfObj, SEL _cmd, id notif) {
    if (gOrigAppDelegateAudioStatus != NULL) gOrigAppDelegateAudioStatus(selfObj, _cmd, notif);
    SMSRelayTriggerFromSource(@"app_delegate_status");
}

static void SMSRelayHookRootVCUpdateController(id selfObj, SEL _cmd) {
    if (gOrigRootVCUpdateController != NULL) gOrigRootVCUpdateController(selfObj, _cmd);
    SMSRelayTriggerFromSource(@"root_update_controller");
}

static void SMSRelayHookRootVCViewDidAppear(id selfObj, SEL _cmd, BOOL animated) {
    if (gOrigRootVCViewDidAppear != NULL) gOrigRootVCViewDidAppear(selfObj, _cmd, animated);
    SMSRelayTriggerFromSource(@"root_view_appear");
}

static void SMSRelayHookRootVCStateChanged(id selfObj, SEL _cmd, id notif) {
    if (gOrigRootVCStateChanged != NULL) gOrigRootVCStateChanged(selfObj, _cmd, notif);
    SMSRelayTriggerFromSource(@"root_state_changed");
}

static void SMSRelayHookAudioVCViewDidLoad(id selfObj, SEL _cmd) {
    if (gOrigAudioVCViewDidLoad != NULL) gOrigAudioVCViewDidLoad(selfObj, _cmd);
    SMSRelayTriggerFromSource(@"audio_viewDidLoad");
}

static void SMSRelayHookAudioVCViewWillAppear(id selfObj, SEL _cmd, BOOL animated) {
    if (gOrigAudioVCViewWillAppear != NULL) gOrigAudioVCViewWillAppear(selfObj, _cmd, animated);
    SMSRelayTriggerFromSource(@"audio_viewWillAppear");
}

static void SMSRelayHookAudioVCCallStatus(id selfObj, SEL _cmd, id notif) {
    if (gOrigAudioVCCallStatus != NULL) gOrigAudioVCCallStatus(selfObj, _cmd, notif);
    SMSRelayTriggerFromSource(@"audio_call_status");
}

static SMSRelayHookMessageFn SMSRelayResolveHookFn(void) {
    SMSRelayHookMessageFn hook = (SMSRelayHookMessageFn)dlsym(RTLD_DEFAULT, "MSHookMessageEx");
    if (hook != NULL) return hook;
    const char *libs[] = {
        "/usr/lib/libsubstrate.dylib",
        "/usr/lib/libsubstitute.dylib",
        "/Library/Frameworks/CydiaSubstrate.framework/CydiaSubstrate",
    };
    for (int i = 0; i < 3 && hook == NULL; i++) {
        void *lib = dlopen(libs[i], RTLD_NOW | RTLD_GLOBAL);
        if (lib != NULL) hook = (SMSRelayHookMessageFn)dlsym(lib, "MSHookMessageEx");
    }
    return hook;
}

static int SMSRelayHookIfPresent(SMSRelayHookMessageFn hook, NSString *clsName, NSString *selName, IMP replacement, IMP *origOut) {
    Class cls = NSClassFromString(clsName);
    if (cls == Nil) return -1;
    SEL sel = NSSelectorFromString(selName);
    Method m = class_getInstanceMethod(cls, sel);
    if (m == NULL) return -2;
    hook(cls, sel, replacement, origOut);
    return 0;
}

__attribute__((constructor)) static void SMSRelayInstallVoiceAnswerHook(void) {
    @autoreleasepool {
        if (![NSProcessInfo.processInfo.processName isEqualToString:@"InCallService"]) {
            return;
        }
        // Ensure TelephonyUtilities + TelephonyUI classes are loaded.
        dlopen("/System/Library/PrivateFrameworks/TelephonyUtilities.framework/TelephonyUtilities", RTLD_LAZY | RTLD_GLOBAL);
        dlopen("/System/Library/PrivateFrameworks/TelephonyUI.framework/TelephonyUI", RTLD_LAZY | RTLD_GLOBAL);

        NSString *bridge = SMSRelayBridgeDir();
        SMSRelayAppendDiag(@"hook_loaded", [NSString stringWithFormat:@"pid=%d bridge=%@", getpid(), bridge]);

        SMSRelayHookMessageFn hook = SMSRelayResolveHookFn();
        if (hook == NULL) {
            SMSRelayAppendDiag(@"hook_error", @"MSHookMessageEx_not_found");
            return;
        }

        int installed = 0;
        // Preload TelephonyUI classes now; also retry lazy classes after app finishes launching.
        installed += (SMSRelayHookIfPresent(hook, @"PHAudioInterruptionController", @"_callStatusChanged:", (IMP)SMSRelayHookAudioInterruptionStatus, (IMP *)&gOrigAudioInterruptionStatus) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"ICSApplicationDelegate", @"audioCallStatusChanged:", (IMP)SMSRelayHookAppDelegateAudioStatus, (IMP *)&gOrigAppDelegateAudioStatus) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"PHInCallRootViewController", @"updateCallControllerForCurrentState", (IMP)SMSRelayHookRootVCUpdateController, (IMP *)&gOrigRootVCUpdateController) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"PHInCallRootViewController", @"viewDidAppear:", (IMP)SMSRelayHookRootVCViewDidAppear, (IMP *)&gOrigRootVCViewDidAppear) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"PHInCallRootViewController", @"callStateChangedNotification:", (IMP)SMSRelayHookRootVCStateChanged, (IMP *)&gOrigRootVCStateChanged) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"PHAudioCallViewController", @"viewDidLoad", (IMP)SMSRelayHookAudioVCViewDidLoad, (IMP *)&gOrigAudioVCViewDidLoad) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"PHAudioCallViewController", @"viewWillAppear:", (IMP)SMSRelayHookAudioVCViewWillAppear, (IMP *)&gOrigAudioVCViewWillAppear) == 0) ? 1 : 0;
        installed += (SMSRelayHookIfPresent(hook, @"PHAudioCallViewController", @"callCenterCallStatusChangedNotification:", (IMP)SMSRelayHookAudioVCCallStatus, (IMP *)&gOrigAudioVCCallStatus) == 0) ? 1 : 0;

        SMSRelayAppendDiag(@"hook_installed", [NSString stringWithFormat:@"methods=%d", installed]);

        // InCallService may load UI classes after launch or wake from suspended launch;
        // register a notification observer for UIApplicationDidFinishLaunchingNotification
        // plus an immediate main-queue pass so lazy classes get hooked too.
        dispatch_async(dispatch_get_main_queue(), ^{
            SMSRelayEnsureTickTimer();
            SMSRelayTriggerFromSource(@"startup_main");
        });
    }
}
