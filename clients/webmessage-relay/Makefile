ARCHS = arm64
TARGET = iphone:clang:latest:12.0
INSTALL_TARGET_PROCESSES = WebMessage

include $(THEOS)/makefiles/common.mk

TWEAK_NAME = SMSRelayWebMessage
SMSRelayWebMessage_FILES = SMSRelayWebMessage.m SMSRelayWebMessageClient.m
SMSRelayWebMessage_CFLAGS = -fobjc-arc
SMSRelayWebMessage_FRAMEWORKS = Foundation CoreFoundation
SMSRelayWebMessage_LIBRARIES = sqlite3

include $(THEOS_MAKE_PATH)/tweak.mk
