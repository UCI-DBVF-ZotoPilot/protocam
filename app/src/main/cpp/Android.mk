LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := protocam_native
LOCAL_SRC_FILES := experimental/native_capture/native_timing_reader.cpp
LOCAL_CPPFLAGS := -std=c++20 -Wall -Wextra -Werror
LOCAL_LDLIBS := -landroid -llog -lmediandk
include $(BUILD_SHARED_LIBRARY)
