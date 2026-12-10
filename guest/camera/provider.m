// SPDX-License-Identifier: GPL-3.0-or-later
// Private class layouts, stream properties and callback signatures were
// observed at the provider boundary on the iPhone14,7 guest.
#include <Accelerate/Accelerate.h>
#include <CoreFoundation/CoreFoundation.h>
#include <CoreMedia/CMFormatDescription.h>
#include <CoreMedia/CMSync.h>
#include <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/socket.h>
#include <unistd.h>
extern int CMDerivedObjectCreate(CFAllocatorRef, const void *, const void *,
                                 CFTypeRef *);
extern const void *FigCaptureDeviceGetClassID(void),
    *FigCaptureStreamGetClassID(void);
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
struct StreamState {
  NSMutableDictionary *properties;
  bool hasStillOutput;
  int width, height;
  bool front;
  int control; /* fd + 1, zero-initialized by Core Media */
};

static int stream_copy(CFTypeRef o, CFStringRef k, CFAllocatorRef a,
                       CFTypeRef *out) {
  (void)a;
  *out = NULL;
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  NSDictionary *empty = [NSDictionary dictionary];
  NSDictionary *configuration =
      @{@"Width" : @(state->width),
        @"Height" : @(state->height),
        @"PixelFormat" : @0x34323076};
  NSDictionary *values = @{
    @"VideoOutputsColorInfo" :
        @{@"PrimaryScaler" : empty, @"StillImage" : empty},
    @"MultipleOutputSupportEnabled" : @YES,
    @"VideoOutputConfigurations" :
        @{@"PrimaryScaler" : configuration, @"StillImage" : configuration},
    @"VideoOutputHandlers" : [NSDictionary dictionary],
    @"VideoOutputsEnabled" : [NSDictionary dictionary],
    @"MinimumFrameRate" : @15,
    @"MaximumFrameRate" : @30,

    @"SupportedColorSpaces" : @[ @0 ],
    @"FormatIndex" : @0,
    @"PortType" : state->front ? @"PortTypeFront" : @"PortTypeBack",
    @"UniqueID" : state->front ? @"Front Camera" : @"Back Camera"
  };
  id v = state->properties[(NSString *)k] ?: values[(NSString *)k];
  if (v) {
    *out = CFRetain((CFTypeRef)v);
    return 0;
  }
  if (CFEqual(k, CFSTR("SupportedPropertiesDictionary"))) {
    NSMutableDictionary *props = [NSMutableDictionary dictionary];
    for (NSString *name in values)
      props[name] = [NSDictionary dictionary];
    for (NSString *name in @[@"PixelSize", @"FocalLength", @"LensFNumber"])
      if (state->properties[name]) props[name] = empty;
    props[@"StillImageCaptureNow"] = [NSDictionary dictionary];
    props[@"SupportedFormatsArray"] = [NSDictionary dictionary];
    *out = CFRetain((CFTypeRef)props);
  } else if (CFEqual(k, CFSTR("SupportedFormatsArray"))) {
    CMFormatDescriptionRef fmt = NULL;
    CMVideoFormatDescriptionCreate(NULL, 0x34323076, state->width, state->height, NULL, &fmt);
    NSDictionary *output = @{
      @"NativeWidth" : @(state->width),
      @"NativeHeight" : @(state->height),
      @"SupportedPixelFormats" : @[ @0x34323076, @0x34323066 ]
    };
    if (fmt) {
      *out = CFRetain((CFTypeRef) @[ @{
        @"SupportedOutputs" :
            @{@"PrimaryScaler" : output, @"StillImage" : output},
        @"SensorWidth" : @(state->width),
        @"SensorHeight" : @(state->height),
        @"FormatDescription" : (id)fmt,
        @"VideoMaxFrameRate" : @30,
        @"VideoMinFrameRate" : @15
      } ]);
      CFRelease(fmt);
    }
  }
  return *out ? 0 : -12784;
}
static int set(CFTypeRef o, CFStringRef k, CFTypeRef v) {
  if (CFEqual(k, CFSTR("FormatIndex")))
    return [(NSNumber *)v intValue] == 0 ? 0 : -12784;
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  if (CFEqual(k, CFSTR("StillImageCaptureNow"))) {
    if (!state->control || !state->hasStillOutput) return -12780;
    const uint8_t shutter = 1;
    return write(state->control - 1, &shutter, 1) == 1 ? 0 : -12780;
  }
  if (!state->properties)
    state->properties = [[NSMutableDictionary alloc] init];
  if (v)
    state->properties[(NSString *)k] = (id)v;
  else
    [state->properties removeObjectForKey:(NSString *)k];
  return 0;
}
typedef void (^FrameHandler)(CVPixelBufferRef, CMTime);
static int stop_stream(CFTypeRef stream) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  if (state->control) {
    int fd = state->control - 1;
    state->control = 0;
    shutdown(fd, SHUT_RDWR);
    close(fd);

  }
  return 0;
}
static bool fill_nv12(CVPixelBufferRef pixel, uint8_t *bytes, size_t width,
                      size_t height) {
  if (CVPixelBufferGetPlaneCount(pixel) != 2 || CVPixelBufferLockBaseAddress(pixel, 0))
    return false;
  const size_t dstWidth = CVPixelBufferGetWidthOfPlane(pixel, 0);
  const size_t dstHeight = CVPixelBufferGetHeightOfPlane(pixel, 0);
  size_t cropWidth = width, cropHeight = height;
  if (width * dstHeight > height * dstWidth)
    cropWidth = (height * dstWidth / dstHeight) & ~(size_t)1;
  else if (width * dstHeight < height * dstWidth)
    cropHeight = (width * dstHeight / dstWidth) & ~(size_t)1;
  // NV12 shares one CbCr pair among four luma samples. Use the same even origin for both planes.
  const size_t left = ((width - cropWidth) / 2) & ~(size_t)1;
  const size_t top = ((height - cropHeight) / 2) & ~(size_t)1;
  vImage_Error err = kvImageNoError;
  for (size_t p = 0; p < 2 && !err; ++p) {
    size_t subsample = p ? 2 : 1;
    uint8_t *plane = p ? bytes + width * height : bytes;
    uint8_t *start = plane + (top / subsample) * width + left;
    vImage_Buffer src = {start, cropHeight / subsample, cropWidth / subsample, width};
    vImage_Buffer dst = {CVPixelBufferGetBaseAddressOfPlane(pixel, p),
                         CVPixelBufferGetHeightOfPlane(pixel, p),
                         CVPixelBufferGetWidthOfPlane(pixel, p),
                         CVPixelBufferGetBytesPerRowOfPlane(pixel, p)};
    if (src.width == dst.width && src.height == dst.height) {
      for (size_t y = 0; y < src.height; ++y)
        memcpy((uint8_t *)dst.data + y * dst.rowBytes, start + y * width, cropWidth);
    } else {
      err = p ? vImageScale_CbCr8(&src, &dst, NULL, kvImageNoFlags)
              : vImageScale_Planar8(&src, &dst, NULL, kvImageNoFlags);
    }
  }
  CVPixelBufferUnlockBaseAddress(pixel, 0);
  return err == kvImageNoError;
}
static bool read_all(int fd, void *out, size_t length) {
  uint8_t *p = out;
  while (length) {
    ssize_t n = read(fd, p, length);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    p += n;
    length -= n;
  }
  return true;
}

struct FrameSize { uint32_t width, height; };

static bool supported_size(struct FrameSize size) {
  return size.width >= 2 && size.height >= 2 && !((size.width | size.height) & 1) &&
         (uint64_t)size.width * size.height <= 4096 * 3072;
}

static void pump(int fd, NSArray *outputs, bool front) {
  struct FrameSize sizes[2];
  if (!read_all(fd, sizes, sizeof(sizes)) || !supported_size(sizes[0]) || !supported_size(sizes[1])) {
    close(fd);
    return;
  }
  size_t capacity = MAX(sizes[0].width * sizes[0].height, sizes[1].width * sizes[1].height);
  uint8_t *buf = malloc(8 + capacity * 3 / 2);
  int count = 0;
  int64_t first = 0;
  CMTime base = kCMTimeInvalid;
  while (buf) {
    uint8_t tag = 0;
    if (!read_all(fd, &tag, 1) || tag > 1) break;
    int frameWidth = sizes[tag].width, frameHeight = sizes[tag].height;
    if (!read_all(fd, buf, 8 + frameWidth * frameHeight * 3 / 2)) break;
    @autoreleasepool {
      for (NSDictionary *output in outputs) {
        BOOL still = [output[@"StillImage"] boolValue];
        if (still != (tag == 1))
          continue;
        CVPixelBufferPoolRef pool = (CVPixelBufferPoolRef)output[@"BufferPool"];
        FrameHandler emit = output[@"PixelBufferHandler"];
        CVPixelBufferRef pixel = NULL;
        if (CVPixelBufferPoolCreatePixelBuffer(NULL, pool, &pixel))
          break;
        if (!fill_nv12(pixel, buf + 8, frameWidth, frameHeight)) {
          CVPixelBufferRelease(pixel);
          continue;
        }
        int64_t ts;
        memcpy(&ts, buf, sizeof(ts));
        if (!first) {
          first = ts;
          base = CMClockGetTime(CMClockGetHostTimeClock());
        }
        CMTime pts = CMTimeAdd(base, CMTimeMake(ts - first, 1000000000));
        CVBufferSetAttachment(pixel, kCVImageBufferYCbCrMatrixKey,
                              kCVImageBufferYCbCrMatrix_ITU_R_601_4,
                              kCVAttachmentMode_ShouldPropagate);
        CVBufferSetAttachment(pixel, CFSTR("MetadataDictionary"),
                              (CFTypeRef) @{@"PortType" : front ? @"PortTypeFront" : @"PortTypeBack"},
                              kCVAttachmentMode_ShouldPropagate);
        emit(pixel, pts);
        if (output == outputs.firstObject)
          count++;
        CVPixelBufferRelease(pixel);
      }
    }
  }
  free(buf);
  close(fd);
  fprintf(stderr, "camera-provider stopped after %d frames\n", count);
}
static int start_stream(CFTypeRef stream) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  if (state->control)
    return 0;
  NSDictionary *props = state->properties;
  NSMutableArray *outputs = [NSMutableArray array];
  BOOL hasStillOutput = NO;
  for (NSString *name in @[ @"PrimaryScaler", @"StillImage" ]) {
    if (![props[@"VideoOutputsEnabled"][name] boolValue])
      continue;
    id block = props[@"VideoOutputHandlers"][name][@"PixelBufferHandler"];
    id pool = props[@"VideoOutputConfigurations"][name][@"BufferPool"];
    if (!block || block == [NSNull null] || !pool)
      return -12780;
    BOOL still = [name isEqualToString:@"StillImage"];
    hasStillOutput |= still;
    [outputs addObject:@{@"BufferPool" : pool, @"PixelBufferHandler" : block,
                         @"StillImage" : @(still)}];
  }
  if (!outputs.count)
    return -12780;
  int fd = open(state->front ? "/dev/idroid-camera-front-stream" : "/dev/idroid-camera-stream", O_RDWR);
  if (fd < 0) {
    perror("camera-provider open");
    return -12780;
  }
  int control = dup(fd);
  if (control < 0) {
    close(fd);
    return -12780;
  }
  state->hasStillOutput = hasStillOutput;
  bool front = state->front;
  state->control = control + 1;
  dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT, 0),
                 ^{
                   pump(fd, outputs, front);
                 });
  return 0;
}

static void stream_dispose(CFTypeRef o) {
  stop_stream(o);
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  [state->properties release];
}
static int stop(CFTypeRef o) {
  (void)o;
  return 0;
}
struct StreamMethods {
  uintptr_t version;
  int (*start)(CFTypeRef);
  int (*stop)(CFTypeRef);
  void *reserved[21];
};
static const struct StreamMethods stream_methods = {
    1, start_stream, stop_stream, {0}};
static const uintptr_t device_methods[24] = {1};
static const struct Base stream_base = {.version = 1,
                                        .storage = sizeof(struct StreamState),
                                        .copy = stream_copy,
                                        .finalize = stream_dispose,
                                        .set = set,
                                        .invalidate = stop_stream};
static const struct Table stream_table = {NULL, &stream_base, &stream_methods};
static int device_copy(CFTypeRef o, CFStringRef k, CFAllocatorRef a,
                       CFTypeRef *out) {
  (void)a;
  *out = NULL;
  if (CFEqual(k, CFSTR("SupportedPropertiesDictionary")))
    *out = CFRetain((CFTypeRef) @{
      @"StreamArray" : [NSDictionary dictionary],
      @"Clock" : [NSDictionary dictionary]
    });
  else if (CFEqual(k, CFSTR("Clock")))
    *out = CFRetain(CMClockGetHostTimeClock());
  else if (CFEqual(k, CFSTR("StreamArray")))
    *out = CFRetain(*(CFArrayRef *)CMBaseObjectGetDerivedStorage(o));
  return *out ? 0 : -12784;
}
static void dispose(CFTypeRef dev) {
  CFArrayRef arr = *(CFArrayRef *)CMBaseObjectGetDerivedStorage(dev);
  if (arr)
    CFRelease(arr);
}
static const struct Base dev_base = {.version = 1,
                                     .storage = sizeof(CFArrayRef),
                                     .copy = device_copy,
                                     .invalidate = stop,
                                     .finalize = dispose};
static const struct Table dev_table = {NULL, &dev_base, device_methods};
int ISPCaptureDeviceCreate(CFAllocatorRef alloc, CFTypeRef deviceID,
                           CFTypeRef *out) {
  (void)deviceID;
  NSDictionary *profile = [NSDictionary dictionaryWithContentsOfFile:
      @"/System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist"];
  NSMutableArray *streams = [NSMutableArray array];
  NSArray *devices = profile[@"AVCaptureDevices"];
  for (NSDictionary *device in devices) {
    NSString *name = device[@"uniqueName"];
    BOOL front = [name isEqualToString:@"Front Camera"];
    if (!front && ![name isEqualToString:@"Back Camera"]) continue;
    NSDictionary *formats = device[@"MultiStream"][@"FigCaptureStreamFormats"];
    // Prepared profiles have one physical stream format per wide-angle lens.
    NSDictionary *format = formats.count == 1 ? [formats allValues].firstObject : nil;
    if (!format) continue;
    CFTypeRef stream = NULL;
    int err = CMDerivedObjectCreate(alloc, &stream_table, FigCaptureStreamGetClassID(), &stream);
    if (err) return err;
    struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
    state->width = [format[@"SensorWidth"] intValue];
    state->height = [format[@"SensorHeight"] intValue];
    state->front = front;
    state->properties = [device[@"iDroidLensProperties"] mutableCopy];
    [streams addObject:(id)stream];
    CFRelease(stream);
  }
  if (!streams.count) return -12780;
  int err = CMDerivedObjectCreate(alloc, &dev_table, FigCaptureDeviceGetClassID(), out);
  if (!err)
    *(CFArrayRef *)CMBaseObjectGetDerivedStorage(*out) = CFArrayCreateCopy(alloc, (CFArrayRef)streams);
  fprintf(stderr, "camera-provider create %d\n", err);
  return err;
}
