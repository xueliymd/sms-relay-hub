#import "SMSRelayVoiceSync.h"
#import "SMSRelayWebMessageClient.h"

#import <arpa/inet.h>
#import <CommonCrypto/CommonDigest.h>
#import <fcntl.h>
#import <os/log.h>
#import <pwd.h>
#import <stdio.h>
#import <sys/file.h>
#import <sys/stat.h>
#import <unistd.h>

static NSString *const kVoiceConfigPath = @"/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist";
static NSString *const kVoiceLegacyPolicyCachePath = @"/var/mobile/Library/Caches/com.smsrelay.voicepolicy.plist";
static NSString *const kVoiceLegacyDiagMirrorPath = @"/var/mobile/Library/Caches/com.smsrelay.voiceanswer.log";
static NSString *const kVoicePolicyEndpoint = @"/api/v1/devices/self/voice-policy";
static NSString *const kVoiceIngestEndpoint = @"/api/v1/ingest/voice-call";
static NSString *const kInCallContainerRoot = @"/var/mobile/Containers/Data/Application";
static NSString *const kInCallBridgeRelative = @"Library/Phone/SMSRelay";
static NSUInteger const kVoiceMaxConfigBytes = 16384;
static NSUInteger const kVoiceMaxAudioBytes = 10 * 1024 * 1024;
// 5s policy refresh so an opened voice window reaches InCallService quickly.
static NSTimeInterval const kVoiceSyncIntervalSeconds = 5.0;

static os_log_t SMSRelayVoiceLog(void) {
    static os_log_t log;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        log = os_log_create("com.smsrelay.webmessage", "voice");
    });
    return log;
}

static BOOL SMSRelayVoiceHostIsPrivateIPv4(NSString *host) {
    if ([host caseInsensitiveCompare:@"localhost"] == NSOrderedSame) return YES;
    struct in_addr address;
    if (inet_pton(AF_INET, host.UTF8String, &address) != 1) return NO;
    uint32_t value = ntohl(address.s_addr);
    return (value >> 24) == 10 || (value >> 24) == 127 || (value >> 20) == 0xAC1 || (value >> 16) == 0xC0A8;
}

static NSDictionary *SMSRelayVoiceLoadConfig(void) {
    int fd = open(kVoiceConfigPath.fileSystemRepresentation, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return nil;
    struct stat st;
    BOOL ok = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == 0 &&
        (st.st_mode & 0077) == 0 && st.st_size > 0 && st.st_size <= (off_t)kVoiceMaxConfigBytes;
    if (!ok) {
        close(fd);
        return nil;
    }
    NSMutableData *data = [NSMutableData dataWithLength:(NSUInteger)st.st_size];
    uint8_t *buf = data.mutableBytes;
    NSUInteger got = 0;
    while (got < data.length) {
        ssize_t n = read(fd, buf + got, data.length - got);
        if (n <= 0) {
            close(fd);
            return nil;
        }
        got += (NSUInteger)n;
    }
    close(fd);
    id plist = [NSPropertyListSerialization propertyListWithData:data options:NSPropertyListImmutable format:nil error:nil];
    if (![plist isKindOfClass:[NSDictionary class]]) return nil;
    NSDictionary *cfg = (NSDictionary *)plist;
    if (![cfg[@"Enabled"] isKindOfClass:[NSNumber class]] || ![cfg[@"Enabled"] boolValue]) return nil;
    if ([cfg[@"VoiceEnabled"] isKindOfClass:[NSNumber class]] && ![cfg[@"VoiceEnabled"] boolValue]) return nil;
    NSString *baseRaw = [cfg[@"BaseURL"] isKindOfClass:[NSString class]] ? cfg[@"BaseURL"] : @"";
    NSString *tokenRaw = [cfg[@"Token"] isKindOfClass:[NSString class]] ? cfg[@"Token"] : @"";
    NSString *base = [baseRaw stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    NSString *token = [tokenRaw stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    while ([base hasSuffix:@"/"]) base = [base substringToIndex:base.length - 1];
    if (base.length == 0 || token.length == 0) return nil;
    NSURLComponents *comp = [NSURLComponents componentsWithString:base];
    if (comp == nil || comp.host.length == 0 || comp.user != nil || comp.password != nil) return nil;
    NSString *scheme = comp.scheme.lowercaseString;
    if (![scheme isEqualToString:@"https"] && !([scheme isEqualToString:@"http"] && SMSRelayVoiceHostIsPrivateIPv4(comp.host))) {
        return nil;
    }
    NSMutableArray<NSString *> *extraDirs = [NSMutableArray array];
    if ([cfg[@"VoiceRecordDirs"] isKindOfClass:[NSArray class]]) {
        for (id item in (NSArray *)cfg[@"VoiceRecordDirs"]) {
            if ([item isKindOfClass:[NSString class]] && ((NSString *)item).length > 0) {
                [extraDirs addObject:(NSString *)item];
            }
        }
    }
    return @{@"base_url": base, @"token": token, @"extra_dirs": extraDirs};
}

// Locate InCallService's sandbox container home via MobileContainerManager metadata.
// Cached for 60 seconds; InCallService's container UUID is stable on iOS 12.
static NSString *SMSRelayInCallContainerHome(void) {
    static NSString *cached = nil;
    static NSTimeInterval cachedAt = 0;
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];
    if (cached != nil && now - cachedAt < 60.0) {
        struct stat st;
        if (stat(cached.fileSystemRepresentation, &st) == 0) return cached;
    }
    NSFileManager *fm = [NSFileManager defaultManager];
    NSArray<NSString *> *entries = [fm contentsOfDirectoryAtPath:kInCallContainerRoot error:nil];
    for (NSString *entry in entries) {
        if ([entry isEqualToString:@"."] || [entry isEqualToString:@".."]) continue;
        NSString *metaPath = [kInCallContainerRoot stringByAppendingPathComponent:entry];
        metaPath = [metaPath stringByAppendingPathComponent:@".com.apple.mobile_container_manager.metadata.plist"];
        NSDictionary *meta = [NSDictionary dictionaryWithContentsOfFile:metaPath];
        if (![meta isKindOfClass:[NSDictionary class]]) continue;
        if ([meta[@"MCMMetadataIdentifier"] isEqualToString:@"com.apple.InCallService"]) {
            cached = [kInCallContainerRoot stringByAppendingPathComponent:entry];
            cachedAt = now;
            return cached;
        }
    }
    return nil;
}

static NSString *SMSRelayVoiceBridgeDir(void) {
    NSString *home = SMSRelayInCallContainerHome();
    if (home == nil) return nil;
    return [home stringByAppendingPathComponent:kInCallBridgeRelative];
}

static NSString *SMSRelayInferCaller(NSString *filename) {
    if ([filename hasPrefix:@"voice_"]) {
        NSString *stem = [filename stringByDeletingPathExtension];
        NSString *rest = [stem substringFromIndex:6];
        NSRange underscore = [rest rangeOfString:@"_" options:NSBackwardsSearch];
        if (underscore.location != NSNotFound) {
            rest = [rest substringToIndex:underscore.location];
        }
        rest = [rest stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
        if (rest.length > 0 && ![rest isEqualToString:@"unknown"]) return rest;
    }
    NSMutableArray<NSString *> *tokens = [NSMutableArray array];
    NSMutableString *cur = [NSMutableString string];
    for (NSUInteger i = 0; i < filename.length; i++) {
        unichar ch = [filename characterAtIndex:i];
        if (ch >= '0' && ch <= '9') {
            [cur appendFormat:@"%C", ch];
        } else {
            if (cur.length >= 4 && cur.length <= 15) [tokens addObject:[cur copy]];
            [cur setString:@""];
        }
    }
    if (cur.length >= 4 && cur.length <= 15) [tokens addObject:[cur copy]];
    for (NSInteger i = (NSInteger)tokens.count - 1; i >= 0; i--) {
        NSString *tok = tokens[(NSUInteger)i];
        if ((tok.length == 8 || tok.length == 14) && ([tok hasPrefix:@"202"] || [tok hasPrefix:@"201"])) {
            continue;
        }
        if (tok.length == 10 && ([tok hasPrefix:@"1"] || [tok hasPrefix:@"2"])) {
            continue;
        }
        return tok;
    }
    return @"未知来电";
}

static uint16_t SMSRelayReadLE16(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t SMSRelayReadLE32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static double SMSRelayWAVDurationSeconds(NSData *data) {
    if (data.length < 44) return 0;
    const uint8_t *bytes = (const uint8_t *)data.bytes;
    if (memcmp(bytes, "RIFF", 4) != 0 || memcmp(bytes + 8, "WAVE", 4) != 0) return 0;
    NSUInteger offset = 12;
    double sampleRate = 0;
    double channels = 1;
    double bitsPerSample = 16;
    while (offset + 8 <= data.length) {
        uint32_t chunkSize = SMSRelayReadLE32(bytes + offset + 4);
        NSUInteger dataStart = offset + 8;
        if (memcmp(bytes + offset, "fmt ", 4) == 0 && chunkSize >= 16 && dataStart + 16 <= data.length) {
            channels = (double)SMSRelayReadLE16(bytes + dataStart + 2);
            sampleRate = (double)SMSRelayReadLE32(bytes + dataStart + 4);
            bitsPerSample = (double)SMSRelayReadLE16(bytes + dataStart + 14);
        } else if (memcmp(bytes + offset, "data", 4) == 0) {
            NSUInteger bytesAvail = data.length - dataStart;
            NSUInteger pcmBytes = chunkSize > 0 && chunkSize <= bytesAvail ? (NSUInteger)chunkSize : bytesAvail;
            double blockAlign = channels * (bitsPerSample / 8.0);
            if (sampleRate <= 0 || blockAlign <= 0) return 0;
            return (double)pcmBytes / (sampleRate * blockAlign);
        }
        offset = dataStart + (NSUInteger)chunkSize + (chunkSize & 1u);
    }
    return 0;
}

static void SMSRelayAppendBridgeStatus(NSString *bridge, NSString *line) {
    NSString *path = [bridge stringByAppendingPathComponent:@"voice_sync_status.log"];
    NSString *text = [NSString stringWithFormat:@"%lld %@\n", (long long)[[NSDate date] timeIntervalSince1970], line ?: @""];
    NSData *bytes = [text dataUsingEncoding:NSUTF8StringEncoding];
    if (bytes.length == 0) return;
    int fd = open(path.fileSystemRepresentation, O_WRONLY | O_CREAT | O_APPEND | O_NOFOLLOW, 0644);
    if (fd < 0) return;
    (void)write(fd, bytes.bytes, bytes.length);
    (void)fchmod(fd, 0644);
    close(fd);
}

static BOOL SMSRelayVoiceSyncCallerAllowed(NSDictionary *policy, NSString *caller) {
    NSString *cleaned = [caller stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (cleaned.length == 0 || [cleaned isEqualToString:@"未知来电"]) {
        return [policy[@"allow_unknown_callers"] boolValue];
    }
    NSArray *prefixes = [policy[@"caller_prefixes"] isKindOfClass:[NSArray class]] ? policy[@"caller_prefixes"] : @[];
    if (prefixes.count == 0) return YES;
    NSMutableString *digits = [NSMutableString string];
    for (NSUInteger i = 0; i < cleaned.length; i++) {
        unichar ch = [cleaned characterAtIndex:i];
        if (ch >= '0' && ch <= '9') [digits appendFormat:@"%C", ch];
    }
    for (id item in prefixes) {
        if (![item isKindOfClass:[NSString class]]) continue;
        NSString *prefix = [(NSString *)item stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
        if (prefix.length > 0 && ([digits hasPrefix:prefix] || [cleaned hasPrefix:prefix])) return YES;
    }
    return NO;
}

static BOOL SMSRelayVoiceShouldSyncFile(BOOL isOwnBridgeDir, NSString *name, NSTimeInterval mtime, NSDictionary *policy, NSTimeInterval now) {
    NSTimeInterval age = now - mtime;
    // Wait at least 2.5s after last write so AVAudioRecorder's WAV header is finalized.
    if (age < 2.5 || age > 1800.0) return NO;
    // Our own recorder only ever creates voice_*.wav after policy already allowed
    // answering. Those files MUST still be uploaded if the window closes or
    // policy is disabled in the meantime (upload takes longer than a 30s window).
    if (isOwnBridgeDir && [name hasPrefix:@"voice_"]) return YES;
    if (![policy isKindOfClass:[NSDictionary class]]) return NO;
    if (![policy[@"enabled"] boolValue]) return NO;
    NSString *mode = [policy[@"mode"] isKindOfClass:[NSString class]] ? policy[@"mode"] : @"window";
    if ([mode isEqualToString:@"off"]) return NO;

    long long expiresEpoch = [policy[@"window_expires_epoch"] longLongValue];
    BOOL inWindowAtMtime = (expiresEpoch > 0 && mtime < (NSTimeInterval)expiresEpoch &&
                            mtime >= (NSTimeInterval)expiresEpoch - 900.0);
    if (inWindowAtMtime) return YES;
    if ([mode isEqualToString:@"always"] || [mode isEqualToString:@"hybrid"]) {
        return SMSRelayVoiceSyncCallerAllowed(policy, SMSRelayInferCaller(name));
    }
    return NO;
}

static void SMSRelayWritePlist0644(NSDictionary *dict, NSString *path) {
    NSData *plistData = [NSPropertyListSerialization dataWithPropertyList:dict
                                                                   format:NSPropertyListBinaryFormat_v1_0
                                                                  options:0
                                                                    error:nil];
    if (plistData.length == 0) return;
    NSData *existing = [NSData dataWithContentsOfFile:path];
    if (existing != nil) {
        id oldObj = [NSPropertyListSerialization propertyListWithData:existing options:NSPropertyListImmutable format:nil error:nil];
        if ([oldObj isKindOfClass:[NSDictionary class]]) {
            NSMutableDictionary *oldMutable = [(NSDictionary *)oldObj mutableCopy];
            [oldMutable removeObjectForKey:@"updated_epoch"];
            NSMutableDictionary *newMutable = [dict mutableCopy];
            [newMutable removeObjectForKey:@"updated_epoch"];
            if ([oldMutable isEqualToDictionary:newMutable]) {
                // Policy unchanged: avoid rewriting flash every 5s; just ensure mode is readable.
                struct stat st;
                if (stat(path.fileSystemRepresentation, &st) == 0 && (st.st_mode & 0044) != 0044) {
                    chmod(path.fileSystemRepresentation, 0644);
                }
                return;
            }
        }
    }
    NSString *tmpPath = [path stringByAppendingFormat:@".tmp.%d", getpid()];
    unlink(tmpPath.fileSystemRepresentation);
    int fd = open(tmpPath.fileSystemRepresentation, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0644);
    if (fd < 0) return;
    const uint8_t *bytes = plistData.bytes;
    NSUInteger written = 0;
    BOOL ok = YES;
    while (written < plistData.length) {
        ssize_t n = write(fd, bytes + written, plistData.length - written);
        if (n <= 0) { ok = NO; break; }
        written += (NSUInteger)n;
    }
    close(fd);
    if (ok) {
        // umask in launchd daemons is 077; explicit chmod is required so `mobile`
        // (InCallService) can read policy.plist written by `root` (WebMessage).
        chmod(tmpPath.fileSystemRepresentation, 0644);
        if (rename(tmpPath.fileSystemRepresentation, path.fileSystemRepresentation) == 0) {
            chmod(path.fileSystemRepresentation, 0644);
        } else {
            unlink(tmpPath.fileSystemRepresentation);
        }
    } else {
        unlink(tmpPath.fileSystemRepresentation);
    }
}

static NSDictionary *SMSRelayBuildSafePolicy(NSDictionary *policy) {
    NSMutableDictionary *safe = [NSMutableDictionary dictionary];
    safe[@"enabled"] = @([policy[@"enabled"] boolValue]);
    safe[@"mode"] = [policy[@"mode"] isKindOfClass:[NSString class]] ? policy[@"mode"] : @"window";
    safe[@"window_expires_epoch"] = [policy[@"window_expires_epoch"] isKindOfClass:[NSNumber class]] ? policy[@"window_expires_epoch"] : @(0);
    safe[@"answer_delay_seconds"] = [policy[@"answer_delay_seconds"] isKindOfClass:[NSNumber class]] ? policy[@"answer_delay_seconds"] : @(2);
    safe[@"max_record_seconds"] = [policy[@"max_record_seconds"] isKindOfClass:[NSNumber class]] ? policy[@"max_record_seconds"] : @(30);
    safe[@"auto_hangup"] = [policy[@"auto_hangup"] isKindOfClass:[NSNumber class]] ? policy[@"auto_hangup"] : @(YES);
    safe[@"allow_unknown_callers"] = [policy[@"allow_unknown_callers"] isKindOfClass:[NSNumber class]] ? policy[@"allow_unknown_callers"] : @(YES);
    NSMutableArray<NSString *> *prefixes = [NSMutableArray array];
    if ([policy[@"caller_prefixes"] isKindOfClass:[NSArray class]]) {
        for (id item in (NSArray *)policy[@"caller_prefixes"]) {
            if ([item isKindOfClass:[NSString class]] && ((NSString *)item).length > 0) {
                [prefixes addObject:(NSString *)item];
            }
        }
    }
    safe[@"caller_prefixes"] = prefixes;
    safe[@"updated_epoch"] = @((long long)[[NSDate date] timeIntervalSince1970]);
    return safe;
}

static void SMSRelayWritePolicyToBridge(NSDictionary *policy) {
    if (![policy isKindOfClass:[NSDictionary class]]) return;
    NSDictionary *safe = SMSRelayBuildSafePolicy(policy);
    SMSRelayWritePlist0644(safe, kVoiceLegacyPolicyCachePath);
    NSString *bridge = SMSRelayVoiceBridgeDir();
    if (bridge == nil) return;
    NSFileManager *fm = [NSFileManager defaultManager];
    // The bridge directory lives inside InCallService's sandbox container and is
    // shared by two different users:
    //   - WebMessage (this process, root): writes policy.plist, reads WAVs/logs
    //   - InCallService (mobile, uid/gid 501): reads policy.plist, writes voice_*.wav
    //     and voiceanswer.log
    // If the directory stays root:mobile 0755, InCallService can read policy.plist
    // (auto-answer and auto-hangup appear to work) but cannot write recordings or
    // logs. Always keep bridge directories owned by mobile:mobile 0755.
    NSString *phoneDir = [bridge stringByDeletingLastPathComponent];
    NSString *containerHome = [phoneDir stringByDeletingLastPathComponent];
    struct passwd *mobilePw = getpwnam("mobile");
    uid_t mobileUid = (mobilePw != NULL) ? mobilePw->pw_uid : 501;
    gid_t mobileGid = (mobilePw != NULL) ? mobilePw->pw_gid : 501;
    [fm createDirectoryAtPath:bridge withIntermediateDirectories:YES
                   attributes:@{NSFilePosixPermissions: @(0755)} error:nil];
    for (NSString *dir in @[containerHome, phoneDir, bridge]) {
        struct stat dst;
        if (stat(dir.fileSystemRepresentation, &dst) != 0 || !S_ISDIR(dst.st_mode)) continue;
        if (dst.st_uid != mobileUid || dst.st_gid != mobileGid) {
            chown(dir.fileSystemRepresentation, mobileUid, mobileGid);
        }
        chmod(dir.fileSystemRepresentation, 0755);
    }
    NSString *target = [bridge stringByAppendingPathComponent:@"policy.plist"];
    SMSRelayWritePlist0644(safe, target);

    // Mirror sandboxed InCallService diag log to a convenient root-readable path.
    NSString *sandboxLog = [bridge stringByAppendingPathComponent:@"voiceanswer.log"];
    struct stat srcSt, dstSt;
    if (stat(sandboxLog.fileSystemRepresentation, &srcSt) == 0 && srcSt.st_size > 0 && srcSt.st_size <= 512 * 1024) {
        BOOL needCopy = YES;
        if (stat(kVoiceLegacyDiagMirrorPath.fileSystemRepresentation, &dstSt) == 0 &&
            dstSt.st_size == srcSt.st_size && dstSt.st_mtimespec.tv_sec >= srcSt.st_mtimespec.tv_sec) {
            needCopy = NO;
        }
        if (needCopy) {
            NSData *logData = [NSData dataWithContentsOfFile:sandboxLog];
            if (logData.length > 0) {
                [logData writeToFile:kVoiceLegacyDiagMirrorPath atomically:YES];
                chmod(kVoiceLegacyDiagMirrorPath.fileSystemRepresentation, 0644);
            }
        }
    }
}

@interface SMSRelayVoiceSync ()
@property(nonatomic, strong) dispatch_queue_t workQueue;
@property(nonatomic, strong) NSURLSession *session;
@property(nonatomic, strong) dispatch_source_t timer;
@property(nonatomic, strong) NSMutableSet<NSString *> *uploadedKeys;
@property(nonatomic, strong) NSMutableSet<NSString *> *inFlightUploadKeys;
@property(nonatomic, strong) NSMutableDictionary<NSString *, NSNumber *> *uploadAttemptTimes;
@property(nonatomic, assign) BOOL started;
@property(nonatomic, assign) BOOL tickInFlight;
@end

@implementation SMSRelayVoiceSync

+ (instancetype)sharedSync {
    static SMSRelayVoiceSync *instance;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        instance = [[SMSRelayVoiceSync alloc] init];
    });
    return instance;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _workQueue = dispatch_queue_create("com.smsrelay.webmessage.voice", DISPATCH_QUEUE_SERIAL);
        _uploadedKeys = [NSMutableSet set];
        _inFlightUploadKeys = [NSMutableSet set];
        _uploadAttemptTimes = [NSMutableDictionary dictionary];
        NSURLSessionConfiguration *cfg = [NSURLSessionConfiguration ephemeralSessionConfiguration];
        cfg.URLCache = nil;
        cfg.HTTPCookieStorage = nil;
        cfg.HTTPShouldSetCookies = NO;
        cfg.timeoutIntervalForRequest = 115.0;
        cfg.timeoutIntervalForResource = 125.0;
        _session = [NSURLSession sessionWithConfiguration:cfg delegate:self delegateQueue:nil];
    }
    return self;
}

- (void)start {
    dispatch_async(self.workQueue, ^{
        if (self.started) return;
        self.started = YES;
        dispatch_source_t t = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, self.workQueue);
        dispatch_source_set_timer(
            t,
            dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1.0 * NSEC_PER_SEC)),
            (uint64_t)(kVoiceSyncIntervalSeconds * NSEC_PER_SEC),
            (uint64_t)(1.0 * NSEC_PER_SEC)
        );
        __weak typeof(self) weakSelf = self;
        dispatch_source_set_event_handler(t, ^{
            [weakSelf tick];
        });
        self.timer = t;
        dispatch_resume(t);
        os_log_info(SMSRelayVoiceLog(), "voice_sync_started_v025");
        // Immediately repair bridge directory ownership without touching any
        // existing policy.plist (the first policy fetch runs 1s after start).
        [self repairBridgePermissions];
    });
}

// Restore the bridge permissions immediately at startup WITHOUT overwriting an
// already valid policy.plist (the tick pulls fresh policy within ~1s anyway).
- (void)repairBridgePermissions {
    NSString *bridge = SMSRelayVoiceBridgeDir();
    if (bridge == nil) return;
    NSFileManager *fm = [NSFileManager defaultManager];
    NSString *phoneDir = [bridge stringByDeletingLastPathComponent];
    NSString *containerHome = [phoneDir stringByDeletingLastPathComponent];
    [fm createDirectoryAtPath:bridge withIntermediateDirectories:YES
                   attributes:@{NSFilePosixPermissions: @(0755)} error:nil];
    struct passwd *mobilePw = getpwnam("mobile");
    uid_t mobileUid = (mobilePw != NULL) ? mobilePw->pw_uid : 501;
    gid_t mobileGid = (mobilePw != NULL) ? mobilePw->pw_gid : 501;
    for (NSString *dir in @[containerHome, phoneDir, bridge]) {
        struct stat dst;
        if (stat(dir.fileSystemRepresentation, &dst) != 0 || !S_ISDIR(dst.st_mode)) continue;
        if (dst.st_uid != mobileUid || dst.st_gid != mobileGid) {
            chown(dir.fileSystemRepresentation, mobileUid, mobileGid);
        }
        chmod(dir.fileSystemRepresentation, 0755);
    }
    NSString *policyPath = [bridge stringByAppendingPathComponent:@"policy.plist"];
    if (access(policyPath.fileSystemRepresentation, R_OK) == 0) {
        chmod(policyPath.fileSystemRepresentation, 0644);
    }
    // Also fix ownership of any pre-existing recorder outputs/logs in the bridge
    // so mobile (InCallService) can append/overwrite them.
    NSArray<NSString *> *entries = [fm contentsOfDirectoryAtPath:bridge error:nil];
    for (NSString *name in entries) {
        BOOL ownedByUs = [name isEqualToString:@"voiceanswer.log"] ||
                         ([name hasPrefix:@"voice_"] && [name.pathExtension.lowercaseString isEqualToString:@"wav"]);
        if (!ownedByUs) continue;
        NSString *full = [bridge stringByAppendingPathComponent:name];
        struct stat st;
        if (lstat(full.fileSystemRepresentation, &st) != 0 || !S_ISREG(st.st_mode)) continue;
        if (st.st_uid != mobileUid || st.st_gid != mobileGid) {
            chown(full.fileSystemRepresentation, mobileUid, mobileGid);
        }
        chmod(full.fileSystemRepresentation, 0644);
    }
}

- (void)tick {
    NSDictionary *cfg = SMSRelayVoiceLoadConfig();
    if (cfg == nil) return;
    if (self.tickInFlight) return;
    [self repairBridgePermissions];
    NSString *baseURL = cfg[@"base_url"];
    NSString *token = cfg[@"token"];
    NSArray<NSString *> *extraDirs = cfg[@"extra_dirs"];
    NSURL *policyURL = [NSURL URLWithString:[baseURL stringByAppendingString:kVoicePolicyEndpoint]];
    if (policyURL == nil) return;

    self.tickInFlight = YES;
    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:policyURL];
    req.HTTPMethod = @"GET";
    req.timeoutInterval = 6.0;
    req.cachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
    [req setValue:@"application/json" forHTTPHeaderField:@"Accept"];
    [req setValue:[@"Bearer " stringByAppendingString:token] forHTTPHeaderField:@"Authorization"];

    __weak typeof(self) weakSelf = self;
    NSURLSessionDataTask *task = [self.session dataTaskWithRequest:req
                                                 completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
        NSDictionary *policy = nil;
        if (error == nil && [response isKindOfClass:[NSHTTPURLResponse class]]) {
            NSInteger status = ((NSHTTPURLResponse *)response).statusCode;
            if (status >= 200 && status < 300 && data.length > 0 && data.length <= 32768) {
                id obj = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
                if ([obj isKindOfClass:[NSDictionary class]]) {
                    policy = (NSDictionary *)obj;
                }
            }
        }
        dispatch_async(weakSelf.workQueue, ^{
            weakSelf.tickInFlight = NO;
            // Always update bridge policy first so window close / expiry takes
            // effect promptly.
            if (policy != nil) {
                SMSRelayWritePolicyToBridge(policy);
            }
            // Always scan after tick (even if policy fetch failed or window just
            // closed): recordings already made by our hook must be uploaded.
            [weakSelf scanAndUploadRecordingsWithBaseURL:baseURL token:token extraDirs:extraDirs policy:policy];
        });
    }];
    [task resume];
}

- (void)scanAndUploadRecordingsWithBaseURL:(NSString *)baseURL
                                     token:(NSString *)token
                                 extraDirs:(NSArray<NSString *> *)extraDirs
                                    policy:(NSDictionary *)policy {
    NSString *bridge = SMSRelayVoiceBridgeDir();
    NSMutableArray<NSDictionary *> *targets = [NSMutableArray array];
    if (bridge != nil) {
        [targets addObject:@{@"dir": bridge, @"own": @YES}];
    }
    NSMutableArray<NSString *> *dirs = [NSMutableArray arrayWithArray:extraDirs];
    [dirs addObjectsFromArray:@[
        @"/var/mobile/Documents/AudioRecorder",
        @"/var/mobile/Media/DCIM/AudioRecorder",
        @"/var/mobile/Library/CallRecorder",
        @"/var/mobile/Documents/CallRecorder",
        @"/var/mobile/Documents/SuperRecorder",
        @"/var/mobile/Documents/Recordings",
    ]];
    for (NSString *d in dirs) {
        [targets addObject:@{@"dir": d, @"own": @NO}];
    }

    NSSet<NSString *> *allowedExts = [NSSet setWithArray:@[@"m4a", @"wav", @"amr", @"caf", @"mp3", @"aac", @"ogg", @"opus"]];
    NSFileManager *fm = [NSFileManager defaultManager];
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];

    // Clean up stale attempt bookkeeping older than 15 minutes.
    NSArray<NSString *> *attemptKeys = self.uploadAttemptTimes.allKeys;
    for (NSString *k in attemptKeys) {
        if (now - [self.uploadAttemptTimes[k] doubleValue] > 900.0) {
            [self.uploadAttemptTimes removeObjectForKey:k];
            [self.uploadedKeys removeObject:k];
        }
    }

    for (NSDictionary *target in targets) {
        NSString *dir = target[@"dir"];
        BOOL isOwn = [target[@"own"] boolValue];
        BOOL isDir = NO;
        if (![fm fileExistsAtPath:dir isDirectory:&isDir] || !isDir) continue;
        NSArray<NSString *> *items = [fm contentsOfDirectoryAtPath:dir error:nil];
        for (NSString *name in items) {
            NSString *ext = name.pathExtension.lowercaseString;
            if (![allowedExts containsObject:ext]) continue;
            NSString *fullPath = [dir stringByAppendingPathComponent:name];
            struct stat st;
            if (lstat(fullPath.fileSystemRepresentation, &st) != 0 || !S_ISREG(st.st_mode)) continue;
            if (st.st_size <= 256 || st.st_size > (off_t)kVoiceMaxAudioBytes) continue;
            if (!SMSRelayVoiceShouldSyncFile(isOwn, name, (NSTimeInterval)st.st_mtime, policy, now)) continue;
            NSString *dedupKey = [NSString stringWithFormat:@"%@|%lld|%ld", fullPath, (long long)st.st_size, (long)st.st_mtime];
            if ([self.uploadedKeys containsObject:dedupKey]) continue;
            if ([self.inFlightUploadKeys containsObject:dedupKey]) continue;
            // Back off 15s after a failed attempt for the same file version.
            NSTimeInterval lastAttempt = [self.uploadAttemptTimes[dedupKey] doubleValue];
            if (lastAttempt > 0 && now - lastAttempt < 15.0) continue;
            [self.inFlightUploadKeys addObject:dedupKey];
            self.uploadAttemptTimes[dedupKey] = @(now);
            os_log_info(SMSRelayVoiceLog(), "voice_upload_start name=%{public}@ size=%lld own=%d", name, (long long)st.st_size, isOwn);
            [self uploadFileAtPath:fullPath
                          filename:name
                         extension:ext
                             mtime:(long)st.st_mtime
                              size:(long long)st.st_size
                                own:isOwn
                           baseURL:baseURL
                             token:token
                          dedupKey:dedupKey];
        }
    }
}

- (void)uploadFileAtPath:(NSString *)fullPath
                filename:(NSString *)filename
               extension:(NSString *)ext
                   mtime:(long)mtime
                    size:(long long)size
                    own:(BOOL)own
                 baseURL:(NSString *)baseURL
                   token:(NSString *)token
                dedupKey:(NSString *)dedupKey {
    NSData *audioData = [NSData dataWithContentsOfFile:fullPath];
    if (audioData.length <= 256 || audioData.length > kVoiceMaxAudioBytes) {
        [self.inFlightUploadKeys removeObject:dedupKey];
        return;
    }
    unsigned char digest[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(audioData.bytes, (CC_LONG)audioData.length, digest);
    char hexBuf[CC_SHA256_DIGEST_LENGTH * 2 + 1];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; i++) {
        snprintf(hexBuf + (i * 2), 3, "%02x", digest[i]);
    }
    hexBuf[CC_SHA256_DIGEST_LENGTH * 2] = '\0';
    NSString *idemKey = [NSString stringWithFormat:@"ios-voice-%.*s", 32, hexBuf];
    NSString *caller = SMSRelayInferCaller(filename);
    NSDate *modDate = [NSDate dateWithTimeIntervalSince1970:(NSTimeInterval)mtime];
    NSISO8601DateFormatter *fmt = [[NSISO8601DateFormatter alloc] init];
    fmt.formatOptions = NSISO8601DateFormatWithInternetDateTime;

    // Attach this device's SIM phone number so platform _resolve_receiving_identity
    // binds the voice message (and its OTP) to the receiving line for phone_number claim.
    NSMutableDictionary *meta = [@{@"capture_mode": @"ios_webmessage_ics"} mutableCopy];
    NSDictionary *sim = [[SMSRelayWebMessageClient sharedClient] simInfoSnapshot];
    if ([sim isKindOfClass:[NSDictionary class]]) {
        if ([sim[@"phone_number"] isKindOfClass:[NSString class]]) meta[@"phone_number"] = sim[@"phone_number"];
        if ([sim[@"carrier_name"] isKindOfClass:[NSString class]]) meta[@"carrier_name"] = sim[@"carrier_name"];
    }

    NSMutableDictionary *payload = [@{
        @"schema_version": @(1),
        @"client_message_id": idemKey,
        @"sender": caller,
        @"received_at": [fmt stringFromDate:modDate] ?: @"",
        @"audio_format": ext,
        @"audio_filename": filename,
        @"audio_base64": [audioData base64EncodedStringWithOptions:0],
        @"sim_slot": @0,
        @"metadata": meta,
    } mutableCopy];
    if ([ext isEqualToString:@"wav"] && audioData.length > 44) {
        double duration = SMSRelayWAVDurationSeconds(audioData);
        payload[@"duration_seconds"] = @(duration > 0 ? duration : ((double)(audioData.length - 44) / 32000.0));
    }

    NSData *body = [NSJSONSerialization dataWithJSONObject:payload options:NSJSONWritingSortedKeys error:nil];
    NSURL *endpoint = [NSURL URLWithString:[baseURL stringByAppendingString:kVoiceIngestEndpoint]];
    if (body.length == 0 || endpoint == nil) {
        [self.inFlightUploadKeys removeObject:dedupKey];
        return;
    }
    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:endpoint];
    req.HTTPMethod = @"POST";
    req.HTTPBody = body;
    req.timeoutInterval = 115.0;
    [req setValue:@"application/json" forHTTPHeaderField:@"Content-Type"];
    [req setValue:@"application/json" forHTTPHeaderField:@"Accept"];
    [req setValue:[@"Bearer " stringByAppendingString:token] forHTTPHeaderField:@"Authorization"];
    [req setValue:idemKey forHTTPHeaderField:@"X-Idempotency-Key"];

    __weak typeof(self) weakSelf = self;
    NSURLSessionDataTask *task = [self.session dataTaskWithRequest:req
                                                 completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
        NSInteger status = [response isKindOfClass:[NSHTTPURLResponse class]] ? ((NSHTTPURLResponse *)response).statusCode : 0;
        NSString *detail = nil;
        if (data.length > 0 && data.length <= 8192) {
            id parsed = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
            if ([parsed isKindOfClass:[NSDictionary class]]) {
                id otp = ((NSDictionary *)parsed)[@"otp_code"] ?: @"none";
                id conf = ((NSDictionary *)parsed)[@"confidence"] ?: @"?";
                detail = [NSString stringWithFormat:@"otp=%@ conf=%@", otp, conf];
            }
        }
        dispatch_async(weakSelf.workQueue, ^{
            [weakSelf.inFlightUploadKeys removeObject:dedupKey];
            weakSelf.uploadAttemptTimes[dedupKey] = @([[NSDate date] timeIntervalSince1970]);
            if (error != nil || status < 200 || status >= 300) {
                [weakSelf.uploadedKeys removeObject:dedupKey];
                os_log_error(SMSRelayVoiceLog(), "voice_upload_failed status=%{public}ld", (long)status);
                NSString *bridge = SMSRelayVoiceBridgeDir();
                if (bridge != nil && own) {
                    SMSRelayAppendBridgeStatus(bridge, [NSString stringWithFormat:@"upload_fail file=%@ status=%ld err=%ld", filename, (long)status, (long)error.code]);
                }
                return;
            }
            [weakSelf.uploadedKeys addObject:dedupKey];
            os_log_info(SMSRelayVoiceLog(), "voice_upload_accepted status=%{public}ld", (long)status);
            NSString *bridge = SMSRelayVoiceBridgeDir();
            if (bridge != nil) {
                SMSRelayAppendBridgeStatus(bridge, [NSString stringWithFormat:@"upload_ok file=%@ status=%ld %@", filename, (long)status, detail ?: @""]);
            }
            if (own && bridge != nil) {
                // Move processed recordings out of the top-level scan folder so a
                // WebMessage restart never re-uploads them, while keeping the audio
                // on disk for diagnostics.
                NSString *archiveDir = [bridge stringByAppendingPathComponent:@"uploaded"];
                [[NSFileManager defaultManager] createDirectoryAtPath:archiveDir withIntermediateDirectories:YES
                                                           attributes:@{NSFilePosixPermissions: @(0755)} error:nil];
                chmod(archiveDir.fileSystemRepresentation, 0755);
                NSString *dest = [archiveDir stringByAppendingPathComponent:filename];
                if (access(dest.fileSystemRepresentation, F_OK) == 0) {
                    dest = [archiveDir stringByAppendingPathComponent:[NSString stringWithFormat:@"%ld_%@", (long)[[NSDate date] timeIntervalSince1970], filename]];
                }
                if (![[NSFileManager defaultManager] moveItemAtPath:fullPath toPath:dest error:nil]) {
                    // Fallback: remove original if move failed (already accepted by server).
                    unlink(fullPath.fileSystemRepresentation);
                }
            }
        });
    }];
    [task resume];
}

- (void)       URLSession:(NSURLSession *)session
                      task:(NSURLSessionTask *)task
willPerformHTTPRedirection:(NSHTTPURLResponse *)response
                newRequest:(NSURLRequest *)request
         completionHandler:(void (^)(NSURLRequest * _Nullable))completionHandler {
    (void)session;
    (void)task;
    (void)response;
    (void)request;
    completionHandler(nil);
}

@end
