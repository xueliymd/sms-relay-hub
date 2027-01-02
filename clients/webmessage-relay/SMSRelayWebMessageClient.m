#import "SMSRelayWebMessageClient.h"
#import "RetryPolicy.h"

#import <CoreTelephony/CTCarrier.h>
#import <CoreTelephony/CTTelephonyNetworkInfo.h>

#import <arpa/inet.h>
#import <fcntl.h>
#import <float.h>
#import <mach/mach_time.h>
#import <math.h>
#import <os/log.h>
#import <sqlite3.h>
#import <sys/stat.h>
#import <unistd.h>

static NSString *const kSMSRelayConfigurationPath = @"/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist";
static NSString *const kSMSRelayDatabasePath = @"/var/mobile/Library/SMS/sms.db";
static NSString *const kSMSRelayEndpointPath = @"/api/v1/ingest/webmessage";
static NSString *const kSMSRelayClientVersion = @"webmessage-relay-0.2.5";
static NSString *const kSMSRelayCommCenterPath = @"/var/wireless/Library/Preferences/com.apple.commcenter.plist";
static NSUInteger const kSMSRelayMaximumQueueDepth = 32;
static NSUInteger const kSMSRelayMaximumConfigurationBytes = 16384;

@interface SMSRelayPendingGUID : NSObject
@property(nonatomic, copy) NSString *guid;
@property(nonatomic, assign) NSTimeInterval firstSeenAt;
@property(nonatomic, assign) NSTimeInterval retryWindowSeconds;
@property(nonatomic, assign) NSUInteger attempts;
@property(nonatomic, assign) BOOL inFlight;
@property(nonatomic, assign) BOOL retryScheduled;
@property(nonatomic, strong, nullable) NSURLSessionDataTask *task;
@end

@implementation SMSRelayPendingGUID
@end

// Unlike wall time or mach_absolute_time, this includes sleep and cannot be
// extended by a clock correction. mach_continuous_time is available on iOS 10+.
static NSTimeInterval SMSRelayMonotonicTime(void) {
    static mach_timebase_info_data_t timebase;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{ mach_timebase_info(&timebase); });
    return (double)mach_continuous_time() * timebase.numer / timebase.denom / 1.0e9;
}

static os_log_t SMSRelayLog(void) {
    static os_log_t log;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        log = os_log_create("com.smsrelay.webmessage", "relay");
    });
    return log;
}

static BOOL SMSRelayReadFile(NSData **output) {
    int descriptor = open(kSMSRelayConfigurationPath.fileSystemRepresentation, O_RDONLY | O_NOFOLLOW);
    if (descriptor < 0) {
        return NO;
    }
    struct stat information;
    BOOL valid = fstat(descriptor, &information) == 0 &&
        S_ISREG(information.st_mode) &&
        information.st_uid == 0 &&
        (information.st_mode & 0077) == 0 &&
        information.st_size > 0 &&
        information.st_size <= (off_t)kSMSRelayMaximumConfigurationBytes;
    if (!valid) {
        close(descriptor);
        return NO;
    }
    NSMutableData *data = [NSMutableData dataWithLength:(NSUInteger)information.st_size];
    uint8_t *bytes = data.mutableBytes;
    NSUInteger total = 0;
    while (total < data.length) {
        ssize_t count = read(descriptor, bytes + total, data.length - total);
        if (count <= 0) {
            close(descriptor);
            return NO;
        }
        total += (NSUInteger)count;
    }
    close(descriptor);
    *output = data;
    return YES;
}


// Reads current active SIM info (carrier via public CoreTelephony API, phone number from
// CommCenter's own on-disk plist, with optional user-configured PhoneNumber override).
// Safe fallbacks everywhere: never throws, never crashes on iOS 12.
static NSString *SMSRelayNormalizeLocalPhone(NSString *raw) {
    if (![raw isKindOfClass:[NSString class]]) return nil;
    NSMutableString *digits = [NSMutableString string];
    for (NSUInteger i = 0; i < raw.length; i++) {
        unichar ch = [raw characterAtIndex:i];
        if (ch == '+' && digits.length == 0) {
            [digits appendFormat:@"%C", ch];
        } else if (ch >= '0' && ch <= '9') {
            [digits appendFormat:@"%C", ch];
        }
    }
    NSString *clean = [NSString stringWithString:digits];
    if ([clean hasPrefix:@"+86"]) clean = [clean substringFromIndex:3];
    else if ([clean hasPrefix:@"86"] && clean.length == 13) clean = [clean substringFromIndex:2];
    if (clean.length < 5 || clean.length > 20) return nil;
    return clean;
}

static NSString *SMSRelayOperatorNameForMCCMNC(NSString *mcc, NSString *mnc) {
    NSString *m = [mcc isKindOfClass:[NSString class]] ? mcc : @"";
    NSString *n = [mnc isKindOfClass:[NSString class]] ? mnc : @"";
    if (n.length == 1) n = [@"0" stringByAppendingString:n];
    if (![m isEqualToString:@"460"]) return nil;
    if ([n isEqualToString:@"00"] || [n isEqualToString:@"02"] || [n isEqualToString:@"07"] ||
        [n isEqualToString:@"08"] || [n isEqualToString:@"20"]) return @"中国移动";
    if ([n isEqualToString:@"01"] || [n isEqualToString:@"06"] || [n isEqualToString:@"09"] ||
        [n isEqualToString:@"10"] || [n isEqualToString:@"11"]) {
        // 46011 is Telecom below; handle explicit set carefully:
    }
    if ([n isEqualToString:@"01"] || [n isEqualToString:@"06"] || [n isEqualToString:@"09"]) return @"中国联通";
    if ([n isEqualToString:@"03"] || [n isEqualToString:@"05"] || [n isEqualToString:@"11"] ||
        [n isEqualToString:@"12"]) return @"中国电信";
    if ([n isEqualToString:@"15"]) return @"中国广电";
    return nil;
}

static NSDictionary *SMSRelayReadSIMInfo(void) {
    static NSDictionary *cached = nil;
    static NSTimeInterval cachedAt = 0;
    static NSObject *lock = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{ lock = [[NSObject alloc] init]; });
    @synchronized (lock) {
        NSTimeInterval now = [[NSDate date] timeIntervalSince1970];
        if (cached != nil && now - cachedAt >= 0 && now - cachedAt < 60.0) {
            return cached;
        }
        NSMutableDictionary *result = [NSMutableDictionary dictionary];

        // 1. Carrier name & MCC/MNC via public CoreTelephony API (available iOS 4+/12).
        @try {
            CTTelephonyNetworkInfo *info = [[CTTelephonyNetworkInfo alloc] init];
            CTCarrier *carrier = nil;
            if (@available(iOS 12.0, *)) {
                NSDictionary<NSString *, CTCarrier *> *providers = [info serviceSubscriberCellularProviders];
                if ([providers isKindOfClass:[NSDictionary class]]) {
                    carrier = [providers objectForKey:@"0000000100000001"] ?: providers.allValues.firstObject;
                }
            } else {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
                carrier = [info subscriberCellularProvider];
#pragma clang diagnostic pop
            }
            NSString *carrierName = carrier.carrierName;
            if ([carrierName isKindOfClass:[NSString class]] && carrierName.length > 0) {
                result[@"carrier_name"] = carrierName;
            }
            NSString *mcc = carrier.mobileCountryCode;
            NSString *mnc = carrier.mobileNetworkCode;
            if ([mcc isKindOfClass:[NSString class]] && mcc.length > 0) result[@"sim_mcc"] = mcc;
            if ([mnc isKindOfClass:[NSString class]] && mnc.length > 0) result[@"sim_mnc"] = mnc;
        } @catch (__unused NSException *exception) {}

        // 2. Read phone number / carrier / ICCID from CommCenter plist (WebMessage runs as root).
        @try {
            NSData *raw = nil;
            int fd = open(kSMSRelayCommCenterPath.fileSystemRepresentation, O_RDONLY | O_NOFOLLOW);
            if (fd >= 0) {
                struct stat st;
                if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size < 1048576) {
                    raw = [NSMutableData dataWithLength:(NSUInteger)st.st_size];
                    ssize_t got = read(fd, ((NSMutableData *)raw).mutableBytes, (size_t)st.st_size);
                    if (got != (ssize_t)st.st_size) raw = nil;
                }
                close(fd);
            }
            if (raw != nil) {
                id plist = [NSPropertyListSerialization propertyListWithData:raw
                                                                     options:NSPropertyListImmutable
                                                                      format:NULL
                                                                       error:nil];
                if ([plist isKindOfClass:[NSDictionary class]]) {
                    NSDictionary *dict = (NSDictionary *)plist;
                    NSString *num = SMSRelayNormalizeLocalPhone(dict[@"PhoneNumber"]);
                    if (num != nil) result[@"phone_number"] = num;
                    if (result[@"carrier_name"] == nil) {
                        NSString *mccVal = [NSString stringWithFormat:@"%@", dict[@"LastKnownServingMcc"] ?: @""];
                        NSString *mncVal = [NSString stringWithFormat:@"%@", dict[@"LastKnownServingMnc"] ?: @""];
                        NSString *byCode = SMSRelayOperatorNameForMCCMNC(mccVal, mncVal);
                        if (byCode != nil) result[@"carrier_name"] = byCode;
                    }
                }
            }
        } @catch (__unused NSException *exception) {}

        // 3. Optional manual override in preferences plist (PhoneNumber key) or read existing config.
        @try {
            NSDictionary *prefs = [NSDictionary dictionaryWithContentsOfFile:kSMSRelayConfigurationPath];
            if ([prefs isKindOfClass:[NSDictionary class]]) {
                NSString *overridePhone = SMSRelayNormalizeLocalPhone(prefs[@"PhoneNumber"]);
                if (overridePhone != nil) result[@"phone_number"] = overridePhone;
            }
        } @catch (__unused NSException *exception) {}

        cached = [result copy];
        cachedAt = now;
        return cached;
    }
}

static BOOL SMSRelayHostIsPrivateIPv4(NSString *host) {
    if ([host caseInsensitiveCompare:@"localhost"] == NSOrderedSame) {
        return YES;
    }
    struct in_addr address;
    if (inet_pton(AF_INET, host.UTF8String, &address) != 1) {
        return NO;
    }
    uint32_t value = ntohl(address.s_addr);
    return (value >> 24) == 10 ||
        (value >> 24) == 127 ||
        (value >> 20) == 0xAC1 ||
        (value >> 16) == 0xC0A8;
}

static NSDictionary *SMSRelayLoadConfiguration(void) {
    NSData *data = nil;
    if (!SMSRelayReadFile(&data)) {
        return nil;
    }
    id plist = [NSPropertyListSerialization propertyListWithData:data
                                                         options:NSPropertyListImmutable
                                                          format:nil
                                                           error:nil];
    if (![plist isKindOfClass:[NSDictionary class]]) {
        return nil;
    }
    NSDictionary *configuration = (NSDictionary *)plist;
    id enabled = configuration[@"Enabled"];
    id baseURLValue = configuration[@"BaseURL"];
    id tokenValue = configuration[@"Token"];
    if (![enabled isKindOfClass:[NSNumber class]] || ![enabled boolValue] ||
        ![baseURLValue isKindOfClass:[NSString class]] ||
        ![tokenValue isKindOfClass:[NSString class]]) {
        return nil;
    }

    NSString *token = [(NSString *)tokenValue stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (token.length < 16 || token.length > 512 ||
        [token rangeOfCharacterFromSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].location != NSNotFound) {
        return nil;
    }
    NSSet *blockedTokens = [NSSet setWithArray:@[@"placeholder", @"change_me", @"replace_me", @"your_token", @"todo", @"xxx"]];
    if ([blockedTokens containsObject:token.lowercaseString]) {
        return nil;
    }

    NSURLComponents *components = [NSURLComponents componentsWithString:(NSString *)baseURLValue];
    if (components == nil || components.host.length == 0 || components.scheme.length == 0 ||
        components.user != nil || components.password != nil ||
        components.query != nil || components.fragment != nil) {
        return nil;
    }
    BOOL secure = [components.scheme caseInsensitiveCompare:@"https"] == NSOrderedSame;
    BOOL privateHTTP = [components.scheme caseInsensitiveCompare:@"http"] == NSOrderedSame &&
        SMSRelayHostIsPrivateIPv4(components.host);
    if (!secure && !privateHTTP) {
        return nil;
    }
    NSString *path = components.path ?: @"";
    while ([path hasSuffix:@"/"] && path.length > 0) {
        path = [path substringToIndex:path.length - 1];
    }
    components.path = [path stringByAppendingString:kSMSRelayEndpointPath];
    NSURL *endpoint = components.URL;
    if (endpoint == nil) {
        return nil;
    }
    id retryValue = configuration[@"RetryWindowSeconds"];
    BOOL integerNumber = [retryValue isKindOfClass:[NSNumber class]] &&
        CFGetTypeID((__bridge CFTypeRef)retryValue) != CFBooleanGetTypeID() &&
        !CFNumberIsFloatType((__bridge CFNumberRef)retryValue);
    NSTimeInterval retryWindow = SMSRelayValidatedRetryWindow(
        integerNumber ? [retryValue doubleValue] : 0.0, integerNumber);
    return @{ @"endpoint": endpoint, @"token": token, @"retry_window_seconds": @(retryWindow) };
}

static NSString *SMSRelayStringColumn(sqlite3_stmt *statement, int column) {
    const unsigned char *value = sqlite3_column_text(statement, column);
    if (value == NULL) {
        return @"";
    }
    NSString *text = [NSString stringWithUTF8String:(const char *)value];
    return text ?: @"";
}

static NSDate *SMSRelayDateFromAppleValue(sqlite3_int64 value) {
    double seconds = (double)value;
    double magnitude = fabs(seconds);
    if (magnitude >= 1.0e17) {
        seconds /= 1.0e9;
    } else if (magnitude >= 1.0e14) {
        seconds /= 1.0e6;
    } else if (magnitude >= 1.0e11) {
        seconds /= 1.0e3;
    }
    return [NSDate dateWithTimeIntervalSince1970:seconds + 978307200.0];
}

static NSString *SMSRelayISO8601String(NSDate *date) {
    static NSDateFormatter *formatter;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        formatter = [[NSDateFormatter alloc] init];
        formatter.locale = [NSLocale localeWithLocaleIdentifier:@"en_US_POSIX"];
        formatter.timeZone = [NSTimeZone timeZoneForSecondsFromGMT:0];
        formatter.dateFormat = @"yyyy-MM-dd'T'HH:mm:ss.SSS'Z'";
    });
    return [formatter stringFromDate:date];
}

@interface SMSRelayWebMessageClient ()
@property(nonatomic, strong) NSMutableDictionary<NSString *, SMSRelayPendingGUID *> *pending;
@property(nonatomic, strong) NSURLSession *session;
@property(nonatomic, strong) dispatch_queue_t stateQueue;
@property(nonatomic, strong) dispatch_source_t expiryTimer;
@end

@implementation SMSRelayWebMessageClient

- (NSDictionary *)simInfoSnapshot {
    return SMSRelayReadSIMInfo();
}

+ (instancetype)sharedClient {
    static SMSRelayWebMessageClient *client;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        client = [[self alloc] initPrivate];
    });
    return client;
}

- (instancetype)init {
    return [SMSRelayWebMessageClient sharedClient];
}

- (instancetype)initPrivate {
    self = [super init];
    if (self) {
        _pending = [NSMutableDictionary dictionary];
        _stateQueue = dispatch_queue_create("com.smsrelay.webmessage.state", DISPATCH_QUEUE_SERIAL);
        _expiryTimer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, _stateQueue);
        __weak typeof(self) weakSelf = self;
        dispatch_source_set_event_handler(_expiryTimer, ^{
            [weakSelf expireStaleEntries];
        });
        dispatch_source_set_timer(_expiryTimer, DISPATCH_TIME_FOREVER, DISPATCH_TIME_FOREVER, 0);
        dispatch_resume(_expiryTimer);
        NSURLSessionConfiguration *configuration = [NSURLSessionConfiguration ephemeralSessionConfiguration];
        configuration.timeoutIntervalForRequest = 10.0;
        configuration.timeoutIntervalForResource = 15.0;
        configuration.URLCache = nil;
        configuration.HTTPCookieStorage = nil;
        configuration.HTTPShouldSetCookies = NO;
        configuration.URLCredentialStorage = nil;
        configuration.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
        NSOperationQueue *delegateQueue = [[NSOperationQueue alloc] init];
        delegateQueue.maxConcurrentOperationCount = 1;
        _session = [NSURLSession sessionWithConfiguration:configuration delegate:self delegateQueue:delegateQueue];
    }
    return self;
}

- (void)enqueueIncomingGUID:(NSString *)guid {
    if (![guid isKindOfClass:[NSString class]] || guid.length == 0 || guid.length > 200) {
        return;
    }
    NSString *incomingGUID = [guid copy];
    NSTimeInterval firstSeen = SMSRelayMonotonicTime();
    dispatch_async(self.stateQueue, ^{
        [self expireStaleEntries];
        NSDictionary *configuration = SMSRelayLoadConfiguration();
        if (self.pending[incomingGUID] != nil || configuration == nil) {
            return;
        }
        if (self.pending.count >= kSMSRelayMaximumQueueDepth) {
            os_log_error(SMSRelayLog(), "relay_queue_full");
            return;
        }
        SMSRelayPendingGUID *entry = [[SMSRelayPendingGUID alloc] init];
        entry.guid = incomingGUID;
        entry.firstSeenAt = firstSeen;
        // Freeze this event's window: editing the plist cannot renew old work.
        entry.retryWindowSeconds = [configuration[@"retry_window_seconds"] doubleValue];
        self.pending[incomingGUID] = entry;
        [self armExpiryTimer];
        [self processGUID:incomingGUID];
    });
}

- (NSDictionary *)payloadForGUID:(NSString *)guid permanentFailure:(BOOL *)permanentFailure {
    *permanentFailure = NO;
    sqlite3 *database = NULL;
    int result = sqlite3_open_v2(kSMSRelayDatabasePath.fileSystemRepresentation,
                                 &database, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, NULL);
    if (result != SQLITE_OK || database == NULL) {
        if (database != NULL) sqlite3_close(database);
        return nil;
    }
    sqlite3_busy_timeout(database, 250);
    static const char *query =
        "SELECT COALESCE(handle.id, chat.chat_identifier, ''), "
        "COALESCE(message.text, ''), message.date, COALESCE(message.service, ''), "
        "message.is_from_me "
        "FROM message "
        "LEFT JOIN handle ON handle.ROWID = message.handle_id "
        "LEFT JOIN chat_message_join ON chat_message_join.message_id = message.ROWID "
        "LEFT JOIN chat ON chat.ROWID = chat_message_join.chat_id "
        "WHERE message.guid = ? LIMIT 1";
    sqlite3_stmt *statement = NULL;
    if (sqlite3_prepare_v2(database, query, -1, &statement, NULL) != SQLITE_OK) {
        sqlite3_close(database);
        return nil;
    }
    sqlite3_bind_text(statement, 1, guid.UTF8String, -1, SQLITE_TRANSIENT);
    NSDictionary *payload = nil;
    if (sqlite3_step(statement) == SQLITE_ROW) {
        BOOL outgoing = sqlite3_column_int(statement, 4) != 0;
        NSString *sender = SMSRelayStringColumn(statement, 0);
        NSString *body = SMSRelayStringColumn(statement, 1);
        if (outgoing || sender.length == 0 || body.length == 0 || body.length > 4096) {
            *permanentFailure = YES;
        } else {
            NSDate *receivedAt = SMSRelayDateFromAppleValue(sqlite3_column_int64(statement, 2));
            NSString *service = SMSRelayStringColumn(statement, 3);
            NSMutableDictionary *mutablePayload = [@{
                @"guid": guid,
                @"sender": sender,
                @"body": body,
                @"received_at": SMSRelayISO8601String(receivedAt),
                @"service": service,
                @"is_from_me": @NO,
                @"client_version": kSMSRelayClientVersion,
            } mutableCopy];
            // iPhone 6 is single-SIM (physical slot 0). Attach active SIM phone/carrier so the
            // platform can bind and identify receiving identity automatically.
            NSDictionary *simInfo = SMSRelayReadSIMInfo();
            if (simInfo.count > 0) {
                mutablePayload[@"sim_slot"] = @0;
                NSMutableDictionary *meta = [NSMutableDictionary dictionary];
                if (simInfo[@"phone_number"] != nil) meta[@"phone_number"] = simInfo[@"phone_number"];
                if (simInfo[@"carrier_name"] != nil) meta[@"carrier_name"] = simInfo[@"carrier_name"];
                if (meta.count > 0) mutablePayload[@"metadata"] = meta;
            }
            payload = mutablePayload;
        }
    }
    sqlite3_finalize(statement);
    sqlite3_close(database);
    return payload;
}

- (NSTimeInterval)remainingQueueLifetimeForEntry:(SMSRelayPendingGUID *)entry {
    return SMSRelayRemainingRetryLifetime(entry.firstSeenAt, entry.retryWindowSeconds, SMSRelayMonotonicTime());
}

- (void)armExpiryTimer {
    NSTimeInterval earliest = DBL_MAX;
    for (SMSRelayPendingGUID *entry in self.pending.allValues) {
        earliest = MIN(earliest, [self remainingQueueLifetimeForEntry:entry]);
    }
    if (earliest == DBL_MAX) {
        dispatch_source_set_timer(self.expiryTimer, DISPATCH_TIME_FOREVER,
                                  DISPATCH_TIME_FOREVER, 0);
        return;
    }
    int64_t nanoseconds = (int64_t)(MAX(earliest, 0.0) * (NSTimeInterval)NSEC_PER_SEC);
    dispatch_source_set_timer(self.expiryTimer,
                              dispatch_time(DISPATCH_TIME_NOW, nanoseconds),
                              DISPATCH_TIME_FOREVER,
                              0);
}

- (void)expireStaleEntries {
    NSArray<SMSRelayPendingGUID *> *entries = self.pending.allValues;
    for (SMSRelayPendingGUID *entry in entries) {
        if ([self remainingQueueLifetimeForEntry:entry] <= 0.0) {
            [entry.task cancel];
            entry.task = nil;
            [self.pending removeObjectForKey:entry.guid];
            os_log_info(SMSRelayLog(), "relay_queue_entry_expired");
        }
    }
    [self armExpiryTimer];
}

- (void)removeEntry:(SMSRelayPendingGUID *)entry {
    SMSRelayPendingGUID *current = self.pending[entry.guid];
    if (current != entry) {
        return;
    }
    [entry.task cancel];
    entry.task = nil;
    [self.pending removeObjectForKey:entry.guid];
    [self armExpiryTimer];
}

- (NSTimeInterval)retryDelayForEntry:(SMSRelayPendingGUID *)entry {
    static const NSTimeInterval delays[] = { 1.0, 2.0, 5.0, 10.0, 15.0, 30.0 };
    NSUInteger count = sizeof(delays) / sizeof(delays[0]);
    NSUInteger index = entry.attempts == 0 ? 0 : MIN(entry.attempts - 1, count - 1);
    return delays[index];
}

- (void)scheduleRetryForEntry:(SMSRelayPendingGUID *)entry {
    if (self.pending[entry.guid] != entry || entry.inFlight || entry.retryScheduled) {
        return;
    }
    NSTimeInterval remaining = [self remainingQueueLifetimeForEntry:entry];
    if (remaining <= 0.0) {
        [self expireStaleEntries];
        return;
    }
    NSTimeInterval delay = [self retryDelayForEntry:entry];
    delay = MIN(delay, remaining);
    entry.retryScheduled = YES;
    NSString *guid = [entry.guid copy];
    __weak SMSRelayPendingGUID *weakEntry = entry;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * (NSTimeInterval)NSEC_PER_SEC)),
                   self.stateQueue, ^{
        SMSRelayPendingGUID *current = self.pending[guid];
        if (current == nil || current != weakEntry) {
            return;
        }
        current.retryScheduled = NO;
        if ([self remainingQueueLifetimeForEntry:current] <= 0.0) {
            [self expireStaleEntries];
            return;
        }
        [self processGUID:guid];
    });
}

- (BOOL)statusIsRetryable:(NSInteger)status {
    return status == 408 || status == 425 || status == 429 ||
        (status >= 500 && status <= 599);
}

- (void)processGUID:(NSString *)guid {
    SMSRelayPendingGUID *entry = self.pending[guid];
    if (entry == nil || entry.inFlight || entry.retryScheduled) {
        return;
    }
    if ([self remainingQueueLifetimeForEntry:entry] <= 0.0) {
        [self expireStaleEntries];
        return;
    }

    NSDictionary *configuration = SMSRelayLoadConfiguration();
    if (configuration == nil) {
        os_log_error(SMSRelayLog(), "relay_configuration_invalid_or_disabled");
        [self removeEntry:entry];
        return;
    }

    entry.attempts += 1;
    BOOL permanentFailure = NO;
    NSDictionary *payload = [self payloadForGUID:guid permanentFailure:&permanentFailure];
    if (payload == nil) {
        if (permanentFailure) {
            [self removeEntry:entry];
        } else {
            [self scheduleRetryForEntry:entry];
        }
        return;
    }

    NSError *serializationError = nil;
    NSData *body = [NSJSONSerialization dataWithJSONObject:payload
                                                   options:0
                                                     error:&serializationError];
    if (body == nil || serializationError != nil) {
        os_log_error(SMSRelayLog(), "relay_payload_serialization_failed");
        [self removeEntry:entry];
        return;
    }

    NSURL *endpoint = configuration[@"endpoint"];
    NSString *token = configuration[@"token"];
    NSTimeInterval remaining = [self remainingQueueLifetimeForEntry:entry];
    if (remaining <= 0.0) {
        [self expireStaleEntries];
        return;
    }
    NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:endpoint];
    request.HTTPMethod = @"POST";
    request.HTTPBody = body;
    request.timeoutInterval = MIN(15.0, remaining);
    [request setValue:@"application/json" forHTTPHeaderField:@"Content-Type"];
    [request setValue:@"application/json" forHTTPHeaderField:@"Accept"];
    [request setValue:[@"Bearer " stringByAppendingString:token]
   forHTTPHeaderField:@"Authorization"];

    entry.inFlight = YES;
    __weak typeof(self) weakSelf = self;
    __weak SMSRelayPendingGUID *weakEntry = entry;
    dispatch_queue_t stateQueue = self.stateQueue;
    NSURLSessionDataTask *task = [self.session dataTaskWithRequest:request
                                                 completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
        dispatch_async(stateQueue, ^{
            SMSRelayWebMessageClient *strongSelf = weakSelf;
            if (strongSelf == nil) {
                return;
            }
            SMSRelayPendingGUID *current = strongSelf.pending[guid];
            if (current == nil || current != weakEntry) {
                return;
            }
            current.inFlight = NO;
            current.task = nil;
            if ([strongSelf remainingQueueLifetimeForEntry:current] <= 0.0) {
                [strongSelf expireStaleEntries];
                return;
            }
            if (error != nil) {
                [strongSelf scheduleRetryForEntry:current];
                return;
            }
            if (![response isKindOfClass:[NSHTTPURLResponse class]]) {
                [strongSelf scheduleRetryForEntry:current];
                return;
            }
            NSInteger status = ((NSHTTPURLResponse *)response).statusCode;
            if (status == 200 || status == 201) {
                // A reverse proxy or old backend can return HTML with status
                // 200. Require the relay API's acceptance acknowledgement.
                id acknowledgement = data.length > 0 && data.length <= 16384
                    ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil]
                    : nil;
                id accepted = [acknowledgement isKindOfClass:[NSDictionary class]]
                    ? acknowledgement[@"accepted"] : nil;
                id messageID = [acknowledgement isKindOfClass:[NSDictionary class]]
                    ? acknowledgement[@"message_id"] : nil;
                if (accepted != (__bridge id)kCFBooleanTrue ||
                    ![messageID isKindOfClass:[NSString class]] || [messageID length] == 0) {
                    os_log_error(SMSRelayLog(), "relay_response_not_accepted");
                    [strongSelf scheduleRetryForEntry:current];
                    return;
                }
                os_log_info(SMSRelayLog(), "relay_upload_accepted");
                [strongSelf removeEntry:current];
                return;
            }
            if ([strongSelf statusIsRetryable:status]) {
                [strongSelf scheduleRetryForEntry:current];
                return;
            }
            os_log_error(SMSRelayLog(), "relay_request_rejected status=%{public}ld", (long)status);
            [strongSelf removeEntry:current];
        });
    }];
    entry.task = task;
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
    os_log_error(SMSRelayLog(), "relay_redirect_blocked");
    completionHandler(nil);
}

@end
