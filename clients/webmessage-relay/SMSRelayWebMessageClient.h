#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

@interface SMSRelayWebMessageClient : NSObject <NSURLSessionDataDelegate, NSURLSessionTaskDelegate>
+ (instancetype)sharedClient;
- (void)enqueueIncomingGUID:(NSString *)guid;
- (NSDictionary *)simInfoSnapshot;
@end

NS_ASSUME_NONNULL_END
