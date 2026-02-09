LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := xrayjni
LOCAL_SRC_FILES := XrayJni.cpp
LOCAL_LDLIBS := -llog -ldl
LOCAL_CPPFLAGS := -std=c++11
include $(BUILD_SHARED_LIBRARY)
