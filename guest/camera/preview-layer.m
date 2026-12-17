// SPDX-License-Identifier: GPL-3.0-or-later
#import <Accelerate/Accelerate.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#import <objc/runtime.h>

// The D27 camera graph uses this helper to copy timing and sample metadata when
// a node replaces an image. It also updates the caller's cached format description.
extern OSStatus BWCMSampleBufferCreateCopyWithNewPixelBuffer(
    CMSampleBufferRef sample, CVPixelBufferRef image, CMVideoFormatDescriptionRef *format,
    CMSampleBufferRef *copy);

// A slow transfer here queues old frames even when Camera2 supplies the latest one.
// Convert the two NV12 planes into the existing preview pool. Leave other matrices
// and layouts to VideoToolbox, and never write into buffers shared with capture.
static bool convertPreview(CVPixelBufferRef source, CVPixelBufferRef image) {
  const size_t width = CVPixelBufferGetWidth(source), height = CVPixelBufferGetHeight(source);
  if (!width || !height || ((width | height) & 1) || CVPixelBufferGetPlaneCount(source) != 2 ||
      CVPixelBufferGetWidthOfPlane(source, 0) != width ||
      CVPixelBufferGetHeightOfPlane(source, 0) != height ||
      CVPixelBufferGetWidthOfPlane(source, 1) != width / 2 ||
      CVPixelBufferGetHeightOfPlane(source, 1) != height / 2)
    return false;

  CFTypeRef matrix = CVBufferCopyAttachment(source, kCVImageBufferYCbCrMatrixKey, NULL);
  const vImage_YpCbCrToARGBMatrix *coefficients = NULL;
  if (matrix) {
    if (CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4))
      coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_601_4;
    else if (CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2))
      coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_709_2;
    CFRelease(matrix);
  }
  if (!coefficients) return false;
  bool full = CVPixelBufferGetPixelFormatType(source) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange;
  // Use the full 8-bit clamping interval, including video headroom and footroom.
  const vImage_YpCbCrPixelRange range = full
      ? (vImage_YpCbCrPixelRange){0, 128, 255, 255, 255, 0, 255, 0}
      : (vImage_YpCbCrPixelRange){16, 128, 235, 240, 255, 0, 255, 0};
  vImage_YpCbCrToARGB info;
  if (vImageConvert_YpCbCrToARGB_GenerateConversion(coefficients, &range, &info,
                                                    kvImage420Yp8_CbCr8, kvImageARGB8888, kvImageNoFlags))
    return false;

  if (CVPixelBufferLockBaseAddress(source, kCVPixelBufferLock_ReadOnly)) return false;
  bool ok = false;
  if (!CVPixelBufferLockBaseAddress(image, 0)) {
    vImage_Buffer y = {CVPixelBufferGetBaseAddressOfPlane(source, 0), height, width,
                       CVPixelBufferGetBytesPerRowOfPlane(source, 0)};
    vImage_Buffer uv = {CVPixelBufferGetBaseAddressOfPlane(source, 1), height / 2, width / 2,
                        CVPixelBufferGetBytesPerRowOfPlane(source, 1)};
    vImage_Buffer dst = {CVPixelBufferGetBaseAddress(image), height, width,
                         CVPixelBufferGetBytesPerRow(image)};
    const uint8_t bgra[] = {3, 2, 1, 0};
    if (y.data && uv.data && dst.data && y.rowBytes >= width && uv.rowBytes >= width &&
        dst.rowBytes >= width * 4)
      ok = vImageConvert_420Yp8_CbCr8ToARGB8888(&y, &uv, &dst, &info, bgra, 255,
                                                 kvImageDoNotTile) == kvImageNoError;
    CVPixelBufferUnlockBaseAddress(image, 0);
  }
  CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
  return ok;
}

@interface IDroidPreviewConverter : NSObject {
  VTPixelTransferSessionRef _transfer;
  CVPixelBufferPoolRef _pool;
  CMVideoFormatDescriptionRef _format;
  size_t _width, _height;
}
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source;
@end

@implementation IDroidPreviewConverter
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source {
  size_t width = CVPixelBufferGetWidth(source), height = CVPixelBufferGetHeight(source);
  if (!_transfer && VTPixelTransferSessionCreate(NULL, &_transfer)) return NULL;
  if (!_pool || width != _width || height != _height) {
    NSDictionary *attributes = @{(id)kCVPixelBufferWidthKey: @(width),
                                 (id)kCVPixelBufferHeightKey: @(height),
                                 (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
                                 (id)kCVPixelBufferIOSurfacePropertiesKey: [NSDictionary dictionary]};
    CVPixelBufferPoolRef pool = NULL;
    if (CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attributes, &pool)) return NULL;
    if (_pool) CVPixelBufferPoolRelease(_pool);
    _pool = pool;
    _width = width;
    _height = height;
  }

  CVPixelBufferRef image = NULL;
  if (CVPixelBufferPoolCreatePixelBuffer(NULL, _pool, &image)) return NULL;
  CMSampleBufferRef copy = NULL;
  if (convertPreview(source, image) || !VTPixelTransferSessionTransferImage(_transfer, source, image))
    BWCMSampleBufferCreateCopyWithNewPixelBuffer(sample, image, &_format, &copy);
  CVPixelBufferRelease(image);
  return copy;
}

- (void)dealloc {
  if (_format) CFRelease(_format);
  if (_pool) CVPixelBufferPoolRelease(_pool);
  if (_transfer) {
    VTPixelTransferSessionInvalidate(_transfer);
    CFRelease(_transfer);
  }
  [super dealloc];
}
@end

static void (*renderSample)(id, SEL, CMSampleBufferRef, id);
static char converterKey;

static void renderPreview(id sink, SEL selector, CMSampleBufferRef sample, id input) {
  CMSampleBufferRef copy = NULL;
  if (sample) {
    CVPixelBufferRef source = CMSampleBufferGetImageBuffer(sample);
    OSType format = source ? CVPixelBufferGetPixelFormatType(source) : 0;
    if (format == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange ||
        format == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) {
      IDroidPreviewConverter *converter = objc_getAssociatedObject(sink, &converterKey);
      if (!converter) {
        converter = [[IDroidPreviewConverter alloc] init];
        objc_setAssociatedObject(sink, &converterKey, converter, OBJC_ASSOCIATION_RETAIN);
        [converter release];
      }
      copy = [converter copyPreview:sample image:source];
    }
  }
  renderSample(sink, selector, copy ?: sample, input);
  if (copy) CFRelease(copy);
}

// Primary preview, thumbnails and capture outputs share upstream buffers. Convert
// at the image queue boundary so the compositor can keep its normal wallpaper path.
// Every image queue sink is converted, not only the stock Camera's preview layer
// (AVSpatialOverCaptureVideoPreviewLayer): another app's preview layer (Magnifier, the
// document scanner) is a sink with another ID, and drew the NV12 buffer black.
__attribute__((constructor)) static void installPreviewConversion(void) {
  Class sink = NSClassFromString(@"BWImageQueueSinkNode");
  Method render = class_getInstanceMethod(sink, NSSelectorFromString(@"renderSampleBuffer:forInput:"));
  if (render)
    renderSample = (void *)method_setImplementation(render, (IMP)renderPreview);
}
