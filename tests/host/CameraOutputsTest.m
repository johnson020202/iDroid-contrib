// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang tests/host/CameraOutputsTest.m -framework Foundation -framework CoreMedia
//   -framework CoreVideo -framework Accelerate -o /tmp/camera-outputs && /tmp/camera-outputs
#import "../../guest/camera/base.h"
#import "../../guest/camera/provider.m"
#include <assert.h>

// Stand in for the private object factory. The pump and pixel pools are real.
static struct StreamState state;
void *CMBaseObjectGetDerivedStorage(CFTypeRef stream) { return &state; }
const void *FigCaptureDeviceGetClassID(void) { abort(); }
const void *FigCaptureStreamGetClassID(void) { abort(); }
int CMDerivedObjectCreate(CFAllocatorRef a, const void *b, const void *c, CFTypeRef *d) { abort(); }
void registerVideoEncoder(OSType codec, NSString *identifier) {}
bool cameraEncoderStarting(void) { return false; }

static NSDictionary *pool_config(int width, int height, OSType format) {
  NSDictionary *attrs = @{(id)kCVPixelBufferWidthKey: @(width),
                          (id)kCVPixelBufferHeightKey: @(height),
                          (id)kCVPixelBufferPixelFormatTypeKey: @(format)};
  CVPixelBufferPoolRef pool = NULL;
  assert(!CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attrs, &pool));
  NSDictionary *config = @{@"BufferPool": (id)pool};
  CVPixelBufferPoolRelease(pool);
  return config;
}

static NSDictionary *configuration(int width, int height) {
  return pool_config(width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange);
}

static void test_dynamic_outputs(void) {
  @autoreleasepool {
    CFTypeRef stream = CFSTR("test");
    pthread_mutex_init(&state.lock, NULL);
    pthread_cond_init(&state.done, NULL);
    state.lockInit = true;
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    NSDictionary *af = @{@"hStart": @950, @"vStart": @0, @"width": @50, @"height": @50};
    NSDictionary *ae = @{@"hStart": @0, @"vStart": @950, @"width": @50, @"height": @50};
    set(stream, CFSTR("AFWindowParams"), (CFTypeRef)@[af]);
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@1024);
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@(NAN));
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@0);
    set(stream, CFSTR("AEWindowParams"), (CFTypeRef)ae);
    uint8_t commands[12];
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 11);
    assert(commands[0] == 248 && commands[5] == 108 && commands[6] == 135);
    close(pair[0]);
    close(pair[1]);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    preview_crop(&state, 1440, 1080);
    const uint8_t replay[] = {108, 135, 5, 160, 4, 56};
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == sizeof(replay));
    assert(!memcmp(commands, replay, sizeof(replay)));
    set(stream, CFSTR("ExposureBias"), NULL);
    set(stream, CFSTR("AEWindowParams"), NULL);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 6);
    assert(commands[0] == 96 && commands[1] == 248);
    close(pair[0]);
    close(pair[1]);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    // Only the surviving focus point is replayed, without the old +2 EV.
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 5);
    assert(commands[0] == 248);
    set(stream, CFSTR("AutoFocusNow"), (CFTypeRef)@YES);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 5);
    assert(commands[0] == 248);
    set(stream, CFSTR("AFWindowParams"), NULL);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 1);
    assert(commands[0] == 2 && !state.point && !state.bias);
    close(pair[0]);
    close(pair[1]);
    state.control = 0;
    __block int previews = 0, frames = 0, photos = 0;
    __block CMTime previewTime = kCMTimeInvalid;
    NSDictionary *previewOnly = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @NO};
    NSDictionary *both = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @YES};
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 1440);
      previewTime = pts;
      if (++previews == 1)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)both);
    };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 640 && CVPixelBufferGetHeight(image) == 480);
      assert(CMTIME_IS_VALID(pts) && CMTimeCompare(pts, previewTime) == 0);
      assert(!CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly));
      assert(*(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(image, 0) == 42);
      CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly);
      if (++frames == 2)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);
    };
    FrameHandler photo = ^(CVPixelBufferRef image, CMTime pts) { photos++; };
    NSDictionary *handlers = @{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
                               @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]},
                               @"StillImage": @{@"PixelBufferHandler": [[photo copy] autorelease]}};
    NSDictionary *configs = @{@"PrimaryScaler": configuration(1440, 1080),
                              @"Extra": configuration(640, 480), @"StillImage": configuration(16, 16)};
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)handlers);
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)configs);
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {16, 16}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    uint8_t *pixels = malloc(1440 * 1080 * 3 / 2);
    memset(pixels, 42, 1440 * 1080 * 3 / 2);
    for (int i = 0; i < 5; ++i) {
      uint8_t tag = i == 2;
      int64_t ts = 1000000000LL + i * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, sizes[tag].width * sizes[tag].height * 3 / 2, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    assert(previews == 4 && frames == 2 && photos == 1);
    stream_dispose(stream);
  }
}

static void init_stream(void) {
  assert(!state.lockInit && !state.properties);
  pthread_mutex_init(&state.lock, NULL);
  pthread_cond_init(&state.done, NULL);
  state.lockInit = true;
}

static void test_fps_and_flash_commands(void) {
  init_stream();
  CFTypeRef stream = CFSTR("fps-and-flash");
  state.front = false;
  state.maxFrameRate = 60;
  state.hasStillOutput = true;
  int pair[2];
  assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
  start_controls(&state, pair[0]);
  assert(!set(stream, CFSTR("MinimumFrameRate"), (CFTypeRef)@15));
  assert(!set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60));
  assert(!set(stream, CFSTR("StillImageCaptureNow"),
              (CFTypeRef)@{@"FlashMode": @"ForceFlashOn"}));
  assert(!set(stream, CFSTR("StillImageCaptureNow"),
              (CFTypeRef)@{@"FlashMode": @"ForceFlashOff"}));
  uint8_t commands[8];
  const uint8_t expected[] = {6, 15, 30, 6, 15, 60, 3, 1};
  assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == sizeof(expected));
  assert(!memcmp(commands, expected, sizeof(expected)));
  state.control = 0;
  close(pair[0]);
  close(pair[1]);
  stream_dispose(stream);
}

static FILE *small_frames(bool zeroTimestamps) {
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{16, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  uint8_t pixels[16 * 16 * 3 / 2];
  memset(pixels, 42, sizeof pixels);
  for (int i = 0; i < 3; ++i) {
    uint8_t tag = 0;
    int64_t ts = zeroTimestamps ? (i < 2 ? 0 : 1000000000000LL)
                                : 1000000000LL + i * 33333333LL;
    assert(fwrite(&tag, 1, 1, input) == 1);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  return input;
}

static void run_small_frames(CFTypeRef stream, bool zeroTimestamps) {
  FILE *input = small_frames(zeroTimestamps);
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
}

static void test_zero_timestamps(void) {
  init_stream();
  CFTypeRef stream = CFSTR("zero-timestamps");
  __block CMTime frameTime = kCMTimeInvalid;
  __block int previews = 0, extra = 0;
  CMTime before = CMClockGetTime(CMClockGetHostTimeClock());
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTIME_IS_VALID(pts));
    frameTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, frameTime) == 0);
    extra++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(16, 16), @"Extra": configuration(16, 16)});
  run_small_frames(stream, true);
  CMTime after = CMClockGetTime(CMClockGetHostTimeClock());
  assert(previews == 3 && extra == 3);
  // The first nonzero camera timestamp reanchors; it is not an absolute offset from zero.
  assert(CMTimeCompare(frameTime, before) >= 0 && CMTimeCompare(frameTime, after) <= 0);
  stream_dispose(stream);
}

static void test_bgra_output(bool native) {
  init_stream();
  CFTypeRef stream = CFSTR("bgra");
  state.width = 32;
  state.height = 16;
  state.port = CFRetain(CFSTR("PortTypeFront"));
  state.unique = CFRetain(CFSTR("test"));
  CFTypeRef formats = NULL;
  assert(!stream_copy(stream, CFSTR("SupportedFormatsArray"), NULL, &formats));
  NSDictionary *outputs = ((NSArray *)formats)[0][@"SupportedOutputs"];
  NSNumber *bgra = @(kCVPixelFormatType_32BGRA);
  assert([outputs[@"PrimaryScaler"][@"SupportedPixelFormats"] containsObject:bgra]);
  assert(![outputs[@"StillImage"][@"SupportedPixelFormats"] containsObject:bgra]);
  CFRelease(formats);
  __block int previews = 0, frames = 0;
  __block CMTime previewTime = kCMTimeInvalid;
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    previewTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, previewTime) == 0);
    assert(CVPixelBufferGetPixelFormatType(pixel) == kCVPixelFormatType_32BGRA);
    assert(CVPixelBufferGetWidth(pixel) == (native ? 32 : 8));
    assert(CVPixelBufferGetHeight(pixel) == (native ? 16 : 8));
    assert(!CVBufferCopyAttachment(pixel, kCVImageBufferYCbCrMatrixKey, NULL));
    assert(!CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly));
    for (size_t y = 0; y < CVPixelBufferGetHeight(pixel); ++y) {
      const uint8_t *row = (const uint8_t *)CVPixelBufferGetBaseAddress(pixel)
                           + y * CVPixelBufferGetBytesPerRow(pixel);
      for (size_t x = 0; x < CVPixelBufferGetWidth(pixel); ++x) {
        const uint8_t *c = row + 4 * x;
        assert(c[0] <= 2 && c[1] <= 2 && c[2] >= 253 && c[3] == 255);
      }
    }
    CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);
    frames++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(32, 16), @"Extra": pool_config(native ? 32 : 8, native ? 16 : 8, kCVPixelFormatType_32BGRA)});
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{32, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  // BT.601 video-range red. In the resized case, the dark sides must be cropped.
  uint8_t pixels[32 * 16 * 3 / 2];
  for (int i = 0; i < 32 * 16; ++i)
    pixels[i] = (native || (i % 32 >= 8 && i % 32 < 24)) ? 81 : 16;
  for (int i = 32 * 16; i < sizeof pixels; i += 2) {
    pixels[i] = 90;
    pixels[i + 1] = 240;
  }
  for (int i = 1; i <= 3; ++i) {
    int64_t ts = i * 33333333LL;
    fputc(0, input);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
  assert(previews == 3 && frames == 3);
  stream_dispose(stream);
}

static void test_camera_intrinsics(void) {
  simd_float3x3 m;
  // Unoriented plist fallback: 3264x2448 at 2.9490196 um -> ~9.6256 x 7.2192 mm, f = 6.72 mm.
  assert(camera_compute_intrinsics(6.72, 2.9490196, 3264, 2448, 1920, 1440, 1920, 1440, &m));
  assert(fabs(m.columns[0].x - 1340.425) < 0.1);
  assert(fabs(m.columns[1].y - 1340.425) < 0.1);
  assert(fabs(m.columns[2].x - 960.0) < 0.01);
  assert(fabs(m.columns[2].y - 720.0) < 0.01);
  assert(fabs(m.columns[2].z - 1.0) < 0.01);

  // Regression: hardware SCALER_ROTATE_AND_CROP_90 vs software 90-degree rotation.
  // Sensor: 8x6 mm, focal: 5 mm, unrotated reader: 1440x1080.
  // Wire-oriented physical axes after 90-degree rotation are 6x8 mm (portrait sensor).
  // HW rotate-and-crop delivers 1440x1080 landscape frames from the 6x8 mm axes:
  //   src_scale = max(1440/6, 1080/8) = 240 px/mm -> f = 5 * 240 = 1200 px.
  assert(camera_compute_intrinsics_phys(5.0, 6.0, 8.0, true, 1440, 1080, 1440, 1080, &m));
  assert(fabs(m.columns[0].x - 1200.0) < 0.01);
  // Software rotation swaps wire dimensions to 1080x1440 matching the 6x8 mm axes:
  //   src_scale = max(1080/6, 1440/8) = 180 px/mm -> f = 5 * 180 = 900 px.
  assert(camera_compute_intrinsics_phys(5.0, 6.0, 8.0, true, 1080, 1440, 1080, 1440, &m));
  assert(fabs(m.columns[0].x - 900.0) < 0.01);

  // Invalid inputs return false.
  assert(!camera_compute_intrinsics(0.0, 2.95, 3264, 2448, 0, 0, 1920, 1440, &m));
  assert(!camera_compute_intrinsics(-6.72, 2.95, 3264, 2448, 0, 0, 1920, 1440, &m));
  assert(!camera_compute_intrinsics(6.72, 0.0, 3264, 2448, 0, 0, 1920, 1440, &m));
  assert(!camera_compute_intrinsics(NAN, 2.95, 3264, 2448, 0, 0, 1920, 1440, &m));
  assert(!camera_compute_intrinsics(INFINITY, 2.95, 3264, 2448, 0, 0, 1920, 1440, &m));
  assert(!camera_compute_intrinsics(6.72, 2.95, 0, 2448, 0, 0, 1920, 1440, &m));
  assert(!camera_compute_intrinsics(6.72, 2.95, 3264, 2448, 0, 0, 0, 1440, &m));
  assert(!camera_compute_intrinsics(6.72, 2.95, 3264, 2448, 0, 0, 1920, 1440, NULL));

  // End-to-end 28-byte calibrated header through pump_stream with NV12 and BGRA outputs.
  init_stream();
  CFTypeRef stream = CFSTR("cal-pump");
  state.width = 32;
  state.height = 16;
  state.port = CFRetain(CFSTR("PortTypeBack"));
  state.unique = CFRetain(CFSTR("test-cal"));
  camera_record_calibration(CFSTR("PortTypeBack"), 3264, 2448,
                            @{@"FocalLength": @6.72, @"PixelSize": @2.9490196});
  __block int nv12_ok = 0, bgra_ok = 0, still_ok = 0;
  void (^verify_sample)(CVPixelBufferRef, int, double, int *) =
      ^(CVPixelBufferRef pixel, int expected_tag, double expected_f, int *counter) {
        CMVideoFormatDescriptionRef fmt = NULL;
        assert(!CMVideoFormatDescriptionCreateForImageBuffer(NULL, pixel, &fmt));
        CMSampleTimingInfo timing = {kCMTimeInvalid, CMTimeMake(1, 30), kCMTimeInvalid};
        CMSampleBufferRef sample = NULL;
        assert(!CMSampleBufferCreateReadyWithImageBuffer(NULL, pixel, fmt, &timing, &sample));
        CFTypeRef tagObj = CVBufferCopyAttachment(pixel, CFSTR("iDroidCameraSourceTag"), NULL);
        int tagVal = -1;
        assert(tagObj && CFGetTypeID(tagObj) == CFNumberGetTypeID());
        assert(CFNumberGetValue((CFNumberRef)tagObj, kCFNumberIntType, &tagVal));
        assert(tagVal == expected_tag);
        CFRelease(tagObj);
        camera_attach_intrinsics(sample);
        CFDataRef data = (CFDataRef)CMGetAttachment(
            sample, kCMSampleBufferAttachmentKey_CameraIntrinsicMatrix, NULL);
        assert(data && CFDataGetLength(data) == (CFIndex)sizeof(simd_float3x3));
        simd_float3x3 got;
        memcpy(&got, CFDataGetBytePtr(data), sizeof(got));
        assert(fabs(got.columns[0].x - expected_f) < 0.05);
        assert(fabs(got.columns[1].y - expected_f) < 0.05);
        CFRelease(sample);
        CFRelease(fmt);
        (*counter)++;
      };
  FrameHandler nv12_h = ^(CVPixelBufferRef pixel, CMTime pts) {
    (void)pts;
    verify_sample(pixel, 0, 20.0, &nv12_ok);
  };
  FrameHandler bgra_h = ^(CVPixelBufferRef pixel, CMTime pts) {
    (void)pts;
    verify_sample(pixel, 0, 20.0, &bgra_ok);
  };
  FrameHandler still_h = ^(CVPixelBufferRef pixel, CMTime pts) {
    (void)pts;
    verify_sample(pixel, 1, 13.333333, &still_ok);
  };
  set(stream, CFSTR("VideoOutputsEnabled"),
      (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES, @"StillImage": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[nv12_h copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[bgra_h copy] autorelease]},
      @"StillImage": @{@"PixelBufferHandler": [[still_h copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(32, 16),
      @"Extra": pool_config(32, 16, kCVPixelFormatType_32BGRA),
      @"StillImage": configuration(16, 16)});

  FILE *input = tmpfile();
  assert(input);
  // Preview 32x16, still 16x16, focal 5.0 mm, wire-oriented sensor 8.0 x 6.0 mm.
  // For 32x16 preview: src_scale=max(32/8,16/6)=4 -> f=5*4=20.0 px.
  // For 16x16 still:   src_scale=max(16/8,16/6)=8/3 -> f=5*8/3=13.3333 px.
  struct FrameSize sizes[] = {{32, 16}, {16, 16}};
  float cal[3] = {5.0f, 8.0f, 6.0f};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  assert(fwrite(cal, sizeof cal, 1, input) == 1);
  uint8_t pixels[32 * 16 * 3 / 2];
  memset(pixels, 64, sizeof pixels);
  uint8_t tag0 = 0, tag1 = 1;
  int64_t ts0 = 1000000000LL, ts1 = 1033333333LL;
  assert(fwrite(&tag0, 1, 1, input) == 1 && fwrite(&ts0, sizeof ts0, 1, input) == 1 &&
         fwrite(pixels, 32 * 16 * 3 / 2, 1, input) == 1);
  assert(fwrite(&tag1, 1, 1, input) == 1 && fwrite(&ts1, sizeof ts1, 1, input) == 1 &&
         fwrite(pixels, 16 * 16 * 3 / 2, 1, input) == 1);
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump_stream(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeBack"), true);
  fclose(input);
  assert(nv12_ok == 1 && bgra_ok == 1 && still_ok == 1);
  stream_dispose(stream);
}

int main(void) {
  @autoreleasepool {
    test_dynamic_outputs();
    test_fps_and_flash_commands();
    test_bgra_output(true);
    test_bgra_output(false);
    test_zero_timestamps();
    test_zero_timestamps();  // A fresh stream starts its own source-frame clock.
    test_camera_intrinsics();
    puts("camera: NV12 and BGRA outputs, zero and nonzero source times, reopen, intrinsics: OK");
  }
}
