LOCAL_PATH:= $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE:= libantigravity_pty
LOCAL_SRC_FILES:= antigravity_pty.c

LOCAL_CFLAGS += -ffile-prefix-map=$(LOCAL_PATH)=.
LOCAL_LDFLAGS += -Wl,--build-id=none -s

include $(BUILD_SHARED_LIBRARY)
