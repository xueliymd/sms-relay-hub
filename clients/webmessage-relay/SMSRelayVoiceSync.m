#import "SMSRelayVoiceSync.h"

#import <arpa/inet.h>
#import <CommonCrypto/CommonDigest.h>
#import <fcntl.h>
#import <os/log.h>
#import <stdio.h>
#import <sys/stat.h>
#import <unistd.h>

static NSString *const kVoiceConfigPath = @"/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist";
static NSString *const kVoicePolicyCachePath = @"/var/mobile/Library/Caches/com.smsrelay.voicepolicy.plist";
static NSString *const kVoicePolicyEndpoint = @"/api/v1/devices/self/voice-policy";
static NSString *const kVoiceIngestEndpoint = @"/api/v1/ingest/voice-call";
static NSUInteger const kVoiceMaxConfigBytes = 16384;
static NSUInteger const kVoiceMaxAudioBytes = 10 * 1024 * 1024;
static NSTimeInterval const kVoiceSyncIntervalSeconds = 15.0;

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

static NSString *SMSRelayInferCaller(NSString *filename) {
    // 本插件自动接听生成的文件名固定为 voice_<caller>_<epoch>.wav：
    // 优先提取中间的 caller，避免把末尾的 10 位 epoch 时间戳误当成来电号码。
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
        // 跳过 10 位 Unix 秒时间戳（如 1798123456），避免当作主叫号码。
        if (tok.length == 10 && ([tok hasPrefix:@"1"] || [tok hasPrefix:@"2"])) {
            continue;
        }
        return tok;
    }
    return @"未知来电";
}

// 与 SMSRelayVoiceAnswer.m 的号段/未知号码判断保持一致，用于第三方录音目录文件的筛选。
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

// 窗口模式在窗口结束后只上传本插件自己的自动接听录音（窗口内来电可能刚过点挂断），
// 不把同目录下其他私人录音/非窗口期通话录音一起传到平台。
static BOOL SMSRelayVoiceShouldSyncFile(NSString *dir, NSString *name, NSTimeInterval mtime, NSDictionary *policy, NSTimeInterval now) {
    NSTimeInterval age = now - mtime;
    if (age < 2.0 || age > 600.0) return NO;
    if (![policy[@"enabled"] boolValue]) return NO;
    NSString *mode = [policy[@"mode"] isKindOfClass:[NSString class]] ? policy[@"mode"] : @"window";
    if ([mode isEqualToString:@"off"]) return NO;

    BOOL ownFile = [dir isEqualToString:@"/var/mobile/Documents/Recordings"] && [name hasPrefix:@"voice_"];
    if (ownFile) return YES;

    long long expiresEpoch = [policy[@"window_expires_epoch"] longLongValue];
    BOOL inWindowAtMtime = (expiresEpoch > 0 && mtime < (NSTimeInterval)expiresEpoch &&
                            mtime >= (NSTimeInterval)expiresEpoch - 900.0);
    if (inWindowAtMtime) return YES;
    if ([mode isEqualToString:@"always"] || [mode isEqualToString:@"hybrid"]) {
        return SMSRelayVoiceSyncCallerAllowed(policy, SMSRelayInferCaller(name));
    }
    return NO;
}

static void SMSRelayWritePolicyCache(NSDictionary *policy) {
    if (![policy isKindOfClass:[NSDictionary class]]) return;
    // Only non-secret routing fields are cached for InCallService (runs as mobile).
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

    NSData *plistData = [NSPropertyListSerialization dataWithPropertyList:safe
                                                                   format:NSPropertyListBinaryFormat_v1_0
                                                                  options:0
                                                                    error:nil];
    if (plistData.length == 0) return;
    NSString *tmpPath = [kVoicePolicyCachePath stringByAppendingString:@".tmp"];
    int fd = open(tmpPath.fileSystemRepresentation, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0644);
    if (fd < 0) return;
    const uint8_t *bytes = plistData.bytes;
    NSUInteger written = 0;
    BOOL ok = YES;
    while (written < plistData.length) {
        ssize_t n = write(fd, bytes + written, plistData.length - written);
        if (n <= 0) {
            ok = NO;
            break;
        }
        written += (NSUInteger)n;
    }
    fchmod(fd, 0644);
    close(fd);
    if (ok) {
        rename(tmpPath.fileSystemRepresentation, kVoicePolicyCachePath.fileSystemRepresentation);
    } else {
        unlink(tmpPath.fileSystemRepresentation);
    }
}

@interface SMSRelayVoiceSync ()
@property(nonatomic, strong) dispatch_queue_t workQueue;
@property(nonatomic, strong) NSURLSession *session;
@property(nonatomic, strong) dispatch_source_t timer;
@property(nonatomic, strong) NSMutableSet<NSString *> *uploadedKeys;
@property(nonatomic, assign) BOOL started;
@property(nonatomic, assign) BOOL policyEnabled;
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
        NSURLSessionConfiguration *cfg = [NSURLSessionConfiguration ephemeralSessionConfiguration];
        cfg.URLCache = nil;
        cfg.HTTPCookieStorage = nil;
        cfg.HTTPShouldSetCookies = NO;
        // 服务端本地模型最坏约 45s（若启用云端兜底再加约 25s），会话超时必须覆盖完整预算。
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
            dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3.0 * NSEC_PER_SEC)),
            (uint64_t)(kVoiceSyncIntervalSeconds * NSEC_PER_SEC),
            (uint64_t)(2.0 * NSEC_PER_SEC)
        );
        __weak typeof(self) weakSelf = self;
        dispatch_source_set_event_handler(t, ^{
            [weakSelf tick];
        });
        self.timer = t;
        dispatch_resume(t);
        os_log_info(SMSRelayVoiceLog(), "voice_sync_started");
    });
}

- (void)tick {
    NSDictionary *cfg = SMSRelayVoiceLoadConfig();
    if (cfg == nil) return;
    NSString *baseURL = cfg[@"base_url"];
    NSString *token = cfg[@"token"];
    NSArray<NSString *> *extraDirs = cfg[@"extra_dirs"];
    NSURL *policyURL = [NSURL URLWithString:[baseURL stringByAppendingString:kVoicePolicyEndpoint]];
    if (policyURL == nil) return;

    NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:policyURL];
    req.HTTPMethod = @"GET";
    req.timeoutInterval = 10.0;
    [req setValue:@"application/json" forHTTPHeaderField:@"Accept"];
    [req setValue:[@"Bearer " stringByAppendingString:token] forHTTPHeaderField:@"Authorization"];

    __weak typeof(self) weakSelf = self;
    NSURLSessionDataTask *task = [self.session dataTaskWithRequest:req
                                                 completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
        if (error != nil || ![response isKindOfClass:[NSHTTPURLResponse class]]) return;
        NSInteger status = ((NSHTTPURLResponse *)response).statusCode;
        if (status < 200 || status >= 300 || data.length == 0 || data.length > 32768) return;
        id obj = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
        if (![obj isKindOfClass:[NSDictionary class]]) return;
        NSDictionary *policy = (NSDictionary *)obj;
        SMSRelayWritePolicyCache(policy);
        BOOL enabled = [policy[@"enabled"] boolValue];
        dispatch_async(weakSelf.workQueue, ^{
            weakSelf.policyEnabled = enabled;
            if (enabled) {
                [weakSelf scanAndUploadRecordingsWithBaseURL:baseURL token:token extraDirs:extraDirs policy:policy];
            }
        });
    }];
    [task resume];
}

- (void)scanAndUploadRecordingsWithBaseURL:(NSString *)baseURL
                                     token:(NSString *)token
                                 extraDirs:(NSArray<NSString *> *)extraDirs
                                    policy:(NSDictionary *)policy {
    NSMutableArray<NSString *> *dirs = [NSMutableArray arrayWithArray:extraDirs];
    [dirs addObjectsFromArray:@[
        @"/var/mobile/Documents/AudioRecorder",
        @"/var/mobile/Media/DCIM/AudioRecorder",
        @"/var/mobile/Library/CallRecorder",
        @"/var/mobile/Documents/CallRecorder",
        @"/var/mobile/Documents/SuperRecorder",
        @"/var/mobile/Documents/Recordings",
    ]];
    NSSet<NSString *> *allowedExts = [NSSet setWithArray:@[@"m4a", @"wav", @"amr", @"caf", @"mp3", @"aac", @"ogg", @"opus"]];
    NSFileManager *fm = [NSFileManager defaultManager];
    NSTimeInterval now = [[NSDate date] timeIntervalSince1970];

    if (self.uploadedKeys.count > 2048) {
        [self.uploadedKeys removeAllObjects];
    }

    for (NSString *dir in dirs) {
        BOOL isDir = NO;
        if (![fm fileExistsAtPath:dir isDirectory:&isDir] || !isDir) continue;
        NSArray<NSString *> *items = [fm contentsOfDirectoryAtPath:dir error:nil];
        for (NSString *name in items) {
            NSString *ext = name.pathExtension.lowercaseString;
            if (![allowedExts containsObject:ext]) continue;
            NSString *fullPath = [dir stringByAppendingPathComponent:name];
            struct stat st;
            if (lstat(fullPath.fileSystemRepresentation, &st) != 0 || !S_ISREG(st.st_mode)) continue;
            if (st.st_size <= 1024 || st.st_size > (off_t)kVoiceMaxAudioBytes) continue;
            if (!SMSRelayVoiceShouldSyncFile(dir, name, (NSTimeInterval)st.st_mtime, policy, now)) continue;
            NSString *dedupKey = [NSString stringWithFormat:@"%@|%lld|%ld", fullPath, (long long)st.st_size, (long)st.st_mtime];
            if ([self.uploadedKeys containsObject:dedupKey]) continue;
            [self.uploadedKeys addObject:dedupKey];
            [self uploadFileAtPath:fullPath
                          filename:name
                         extension:ext
                             mtime:(long)st.st_mtime
                              size:(long long)st.st_size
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
                 baseURL:(NSString *)baseURL
                   token:(NSString *)token
                dedupKey:(NSString *)dedupKey {
    NSData *audioData = [NSData dataWithContentsOfFile:fullPath];
    if (audioData.length <= 1024 || audioData.length > kVoiceMaxAudioBytes) {
        [self.uploadedKeys removeObject:dedupKey];
        return;
    }
    (void)size;
    // 由音频内容 SHA-256 派生固定幂等键；配合 SortedKeys 序列化，重传请求体逐字节一致，
    // 服务端超时重试只会命中 duplicate 去重，不会再生成第二条语音记录。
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
    NSDictionary *payload = @{
        @"schema_version": @(1),
        @"client_message_id": idemKey,
        @"sender": caller,
        @"received_at": [fmt stringFromDate:modDate] ?: @"",
        @"audio_format": ext,
        @"audio_filename": filename,
        @"audio_base64": [audioData base64EncodedStringWithOptions:0],
        @"metadata": @{@"capture_mode": @"ios_webmessage"},
    };
    NSData *body = [NSJSONSerialization dataWithJSONObject:payload options:NSJSONWritingSortedKeys error:nil];
    NSURL *endpoint = [NSURL URLWithString:[baseURL stringByAppendingString:kVoiceIngestEndpoint]];
    if (body.length == 0 || endpoint == nil) {
        [self.uploadedKeys removeObject:dedupKey];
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
        (void)data;
        NSInteger status = [response isKindOfClass:[NSHTTPURLResponse class]] ? ((NSHTTPURLResponse *)response).statusCode : 0;
        if (error != nil || status < 200 || status >= 300) {
            dispatch_async(weakSelf.workQueue, ^{
                [weakSelf.uploadedKeys removeObject:dedupKey];
            });
            os_log_error(SMSRelayVoiceLog(), "voice_upload_failed status=%{public}ld", (long)status);
            return;
        }
        os_log_info(SMSRelayVoiceLog(), "voice_upload_accepted");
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
