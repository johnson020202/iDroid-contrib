// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang -fobjc-arc -framework Foundation -L/opt/homebrew/opt/libarchive/lib -Wl,-rpath,/opt/homebrew/opt/libarchive/lib -larchive guest/share/Preview.m tests/host/PreviewTest.m -o /tmp/preview-test && /tmp/preview-test
#import <Foundation/Foundation.h>
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

extern NSDictionary *packagePreview(NSString *path, BOOL *ambiguous);

static void appendLE16(NSMutableData *data, uint16_t value) {
  uint8_t bytes[2] = {(uint8_t)value, (uint8_t)(value >> 8)};
  [data appendBytes:bytes length:2];
}

static void appendLE32(NSMutableData *data, uint32_t value) {
  uint8_t bytes[4] = {(uint8_t)value, (uint8_t)(value >> 8), (uint8_t)(value >> 16),
                      (uint8_t)(value >> 24)};
  [data appendBytes:bytes length:4];
}

static uint32_t crc32Bytes(const uint8_t *bytes, size_t len) {
  uint32_t crc = 0xffffffffu;
  for (size_t i = 0; i < len; i++) {
    crc ^= bytes[i];
    for (int b = 0; b < 8; b++) {
      crc = (crc & 1u) ? (crc >> 1) ^ 0xedb88320u : (crc >> 1);
    }
  }
  return crc ^ 0xffffffffu;
}

// Writes an uncompressed (STORED) ZIP archive so arbitrary member names are preserved verbatim.
static NSString *writeZip(NSString *dir, NSString *fileName,
                          NSArray<NSArray *> *entries) {
  NSMutableData *zip = [NSMutableData data];
  NSMutableData *central = [NSMutableData data];
  for (NSArray *pair in entries) {
    NSData *name = [(NSString *)pair[0] dataUsingEncoding:NSUTF8StringEncoding];
    NSData *body = pair[1];
    uint32_t offset = (uint32_t)zip.length;
    uint32_t crc = crc32Bytes(body.bytes, body.length);
    uint32_t size = (uint32_t)body.length;

    appendLE32(zip, 0x04034b50u);
    appendLE16(zip, 20);
    appendLE16(zip, 0);
    appendLE16(zip, 0);  // stored
    appendLE16(zip, 0);
    appendLE16(zip, 0);
    appendLE32(zip, crc);
    appendLE32(zip, size);
    appendLE32(zip, size);
    appendLE16(zip, (uint16_t)name.length);
    appendLE16(zip, 0);
    [zip appendData:name];
    [zip appendData:body];

    appendLE32(central, 0x02014b50u);
    appendLE16(central, 20);
    appendLE16(central, 20);
    appendLE16(central, 0);
    appendLE16(central, 0);  // stored
    appendLE16(central, 0);
    appendLE16(central, 0);
    appendLE32(central, crc);
    appendLE32(central, size);
    appendLE32(central, size);
    appendLE16(central, (uint16_t)name.length);
    appendLE16(central, 0);
    appendLE16(central, 0);
    appendLE16(central, 0);
    appendLE16(central, 0);
    appendLE32(central, 0);
    appendLE32(central, offset);
    [central appendData:name];
  }
  uint32_t cdOffset = (uint32_t)zip.length;
  uint32_t cdSize = (uint32_t)central.length;
  [zip appendData:central];
  appendLE32(zip, 0x06054b50u);
  appendLE16(zip, 0);
  appendLE16(zip, 0);
  appendLE16(zip, (uint16_t)entries.count);
  appendLE16(zip, (uint16_t)entries.count);
  appendLE32(zip, cdSize);
  appendLE32(zip, cdOffset);
  appendLE16(zip, 0);

  NSString *path = [dir stringByAppendingPathComponent:fileName];
  assert([zip writeToFile:path atomically:YES]);
  return path;
}

static NSData *samplePlist(void) {
  NSDictionary *dict = @{
    @"CFBundleIdentifier": @"dev.idroid.preview-test",
    @"CFBundleName": @"PreviewTest",
    @"CFBundleIconFile": @"AppIcon60x60",
  };
  NSData *data = [NSPropertyListSerialization dataWithPropertyList:dict
                                                            format:NSPropertyListXMLFormat_v1_0
                                                           options:0
                                                             error:nil];
  assert(data.length > 0);
  return data;
}

static void checkIconCase(NSString *dir, NSString *label, NSArray<NSArray *> *entries,
                          NSData *expectedIcon) {
  NSString *path = writeZip(dir, [label stringByAppendingString:@".ipa"], entries);
  BOOL ambiguous = YES;
  NSDictionary *preview = packagePreview(path, &ambiguous);
  assert(!ambiguous);
  assert([preview[@"CFBundleIdentifier"] isEqual:@"dev.idroid.preview-test"]);
  if (expectedIcon) {
    if (![preview[@"icon"] isEqual:expectedIcon]) {
      fprintf(stderr, "FAIL %s: got icon=%s\n", label.UTF8String,
              preview[@"icon"] ? "wrong-bytes" : "nil");
      exit(1);
    }
    printf("PASS %s: icon matched (%lu bytes)\n", label.UTF8String,
           (unsigned long)expectedIcon.length);
  } else {
    if (preview[@"icon"] != nil) {
      fprintf(stderr, "FAIL %s: unexpectedly accepted icon\n", label.UTF8String);
      exit(1);
    }
    printf("PASS %s: icon rejected as expected\n", label.UTF8String);
  }
}

int main(void) {
  @autoreleasepool {
    NSString *dir = [NSTemporaryDirectory()
        stringByAppendingPathComponent:[@"preview-test-" stringByAppendingString:NSUUID.UUID.UUIDString]];
    assert([NSFileManager.defaultManager createDirectoryAtPath:dir
                                   withIntermediateDirectories:YES
                                                    attributes:nil
                                                         error:nil]);
    NSData *plist = samplePlist();
    NSData *icon = [@"FAKEPNG" dataUsingEncoding:NSUTF8StringEncoding];
    NSData *stale = [@"STALEPNG" dataUsingEncoding:NSUTF8StringEncoding];
    NSData *wrong = [@"WRONGPNG" dataUsingEncoding:NSUTF8StringEncoding];

    checkIconCase(dir, @"canonical-icon",
                  @[
                    @[@"Payload/Demo.app/AppIcon60x60@3x.png", icon],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"dot-segment",
                  @[
                    @[@"Payload/Demo.app/./AppIcon60x60@3x.png", icon],
                    @[@"Payload/Demo.app/./Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"double-slash",
                  @[
                    @[@"Payload/Demo.app//AppIcon60x60@2x.png", icon],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"dotdot-inside-app",
                  @[
                    @[@"Payload/Demo.app/Assets/../AppIcon60x60@3x.png", icon],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"leading-dotslash-and-payload-dotdot",
                  @[
                    @[@"./Payload/../Payload/Demo.app/AppIcon60x60.png", icon],
                    @[@"./Payload/Demo.app/Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"duplicate-mixed-alias-last-wins",
                  @[
                    @[@"Payload/Demo.app/Assets/../AppIcon60x60@3x.png", stale],
                    @[@"Payload/Demo.app/AppIcon60x60@3x.png", icon],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"duplicate-canonical-then-dot-alias-last-wins",
                  @[
                    @[@"Payload/Demo.app/AppIcon60x60@3x.png", stale],
                    @[@"./Payload/Demo.app/./AppIcon60x60@3x.png", icon],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  icon);
    checkIconCase(dir, @"reject-other-app-via-dotdot",
                  @[
                    @[@"Payload/Demo.app/../Other.app/AppIcon60x60@3x.png", wrong],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  nil);
    checkIconCase(dir, @"reject-outside-payload",
                  @[
                    @[@"Payload/../AppIcon60x60@3x.png", wrong],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  nil);
    checkIconCase(dir, @"reject-non-payload",
                  @[
                    @[@"__MACOSX/Payload/Demo.app/AppIcon60x60@3x.png", wrong],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  nil);
    checkIconCase(dir, @"reject-unlisted-png",
                  @[
                    @[@"Payload/Demo.app/Unlisted.png", wrong],
                    @[@"Payload/Demo.app/Info.plist", plist],
                  ],
                  nil);

    [NSFileManager.defaultManager removeItemAtPath:dir error:nil];
  }
  return 0;
}
