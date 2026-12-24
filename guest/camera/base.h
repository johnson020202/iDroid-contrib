// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <CoreFoundation/CoreFoundation.h>
#include <CoreMedia/CoreMedia.h>
#include <CoreVideo/CoreVideo.h>
#include <simd/simd.h>
#include <stdbool.h>
#include <stddef.h>

bool camera_stream_intrinsics_for_source(CFStringRef port, int source_tag,
                                         size_t width, size_t height,
                                         simd_float3x3 *out);
bool camera_stream_intrinsics(CFStringRef port, size_t width, size_t height,
                              simd_float3x3 *out);

static inline void camera_attach_intrinsics(CMSampleBufferRef sample) {
  if (!sample || CMGetAttachment(sample, kCMSampleBufferAttachmentKey_CameraIntrinsicMatrix, NULL))
    return;
  CVPixelBufferRef image = CMSampleBufferGetImageBuffer(sample);
  if (!image) return;
  CFDictionaryRef meta = (CFDictionaryRef)CMGetAttachment(sample, CFSTR("MetadataDictionary"), NULL);
  CFTypeRef copiedMeta = NULL;
  if (!meta) {
    copiedMeta = CVBufferCopyAttachment(image, CFSTR("MetadataDictionary"), NULL);
    meta = (CFDictionaryRef)copiedMeta;
  }
  CFStringRef port = (meta && CFGetTypeID(meta) == CFDictionaryGetTypeID())
                         ? (CFStringRef)CFDictionaryGetValue(meta, CFSTR("PortType"))
                         : NULL;
  int source_tag = 0;
  CFTypeRef tagObj = CMGetAttachment(sample, CFSTR("iDroidCameraSourceTag"), NULL);
  CFTypeRef copiedTag = NULL;
  if (!tagObj) {
    copiedTag = CVBufferCopyAttachment(image, CFSTR("iDroidCameraSourceTag"), NULL);
    tagObj = copiedTag;
  }
  if (tagObj && CFGetTypeID(tagObj) == CFNumberGetTypeID()) {
    int parsed = 0;
    if (CFNumberGetValue((CFNumberRef)tagObj, kCFNumberIntType, &parsed) && parsed == 1)
      source_tag = 1;
  }
  if (port && CFGetTypeID(port) == CFStringGetTypeID()) {
    simd_float3x3 matrix = {0};
    if (camera_stream_intrinsics_for_source(port, source_tag,
                                            CVPixelBufferGetWidth(image),
                                            CVPixelBufferGetHeight(image),
                                            &matrix)) {
      CFDataRef data = CFDataCreate(NULL, (const UInt8 *)&matrix, sizeof(matrix));
      if (data) {
        CMSetAttachment(sample, kCMSampleBufferAttachmentKey_CameraIntrinsicMatrix,
                        data, kCMAttachmentMode_ShouldPropagate);
        CFRelease(data);
      }
    }
  }
  if (copiedTag) CFRelease(copiedTag);
  if (copiedMeta) CFRelease(copiedMeta);
}

// CMBaseObject layout observed at the iPhone14,7 capture provider boundary.
extern int CMDerivedObjectCreate(CFAllocatorRef, const void *, const void *,
                                 CFTypeRef *);
extern void *CMBaseObjectGetDerivedStorage(CFTypeRef);

typedef int (*CopyProperty)(CFTypeRef, CFStringRef, CFAllocatorRef,
                            CFTypeRef *);
typedef int (*SetProperty)(CFTypeRef, CFStringRef, CFTypeRef);
struct Base {
  uintptr_t version;
  size_t storage;
  void *equal;
  int (*invalidate)(CFTypeRef);
  void (*finalize)(CFTypeRef);
  void *description;
  CopyProperty copy;
  SetProperty set;
  void *barrier, *protocols;
};
struct Table {
  const void *reserved;
  const struct Base *base;
  const void *methods;
};
