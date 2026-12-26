#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

@interface SMSRelayVoiceSync : NSObject <NSURLSessionTaskDelegate>
+ (instancetype)sharedSync;
- (void)start;
@end

NS_ASSUME_NONNULL_END
