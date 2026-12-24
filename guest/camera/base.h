// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <CoreFoundation/CoreFoundation.h>
#include <stdbool.h>

struct CameraPreviewPacer {
  double last_preview;
  double last_pts;
  double frame_interval;
  double min_lag;
  bool has_min;
};

static inline bool camera_should_skip_preview(double now, double pts, bool synced,
                                              struct CameraPreviewPacer *pacer) {
  if (pacer->last_pts > 0.0 && pts > pacer->last_pts && pts - pacer->last_pts < 0.2) {
    double dt = pts - pacer->last_pts;
    pacer->frame_interval = pacer->frame_interval > 0.0
                                ? (pacer->frame_interval * 0.75 + dt * 0.25)
                                : dt;
  }
  pacer->last_pts = pts;
  double lag = now - pts;
  if (!(lag >= 0.0)) lag = 0.0;
  double excess = lag;
  if (synced) {
    // Only host-clock-synchronized frames may update the stream baseline so an
    // arrival-anchored startup frame cannot pin min_lag near zero and halve cadence.
    if (!pacer->has_min || lag < pacer->min_lag) {
      pacer->min_lag = lag;
      pacer->has_min = true;
    }
    const double kMaxBaselineLag = 0.500;
    double baseline = pacer->min_lag > kMaxBaselineLag ? kMaxBaselineLag : pacer->min_lag;
    excess = lag - baseline;
  }
  double cadence = (pacer->frame_interval > 0.010 && pacer->frame_interval < 0.025) ? 0.030 : 0.060;
  if (excess > 0.100 && pacer->last_preview > 0.0 && now - pacer->last_preview < cadence)
    return true;
  pacer->last_preview = now;
  return false;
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
