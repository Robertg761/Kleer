// Test-only, compiled separately. ScreenCaptureKit cannot start a stream for a
// window wholly outside the displays. Use a single-window snapshot of our own
// offscreen test window, never the desktop, and keep the samples in memory.
#import <AppKit/AppKit.h>
#import <IOSurface/IOSurface.h>
#import <QuartzCore/QuartzCore.h>

static NSWindow *playerWindow(void) {
    for (NSWindow *candidate in NSApp.windows) {
        if (!candidate.visible || ![candidate.title isEqualToString:@"Kleer playback check"]) continue;
        for (NSScreen *screen in NSScreen.screens) {
            if (NSIntersectsRect(screen.frame, candidate.frame)) return nil;
        }
        return candidate;
    }
    return nil;
}

// Keep three successive pictures in use, as a slow compositor or screen recorder can.
static IOSurfaceRef held[3];
static int count;
int holdPlayerFrame(void) {
    dispatch_sync(dispatch_get_main_queue(), ^{
        if (count == 3) return;
        for (CALayer *layer in playerWindow().contentView.layer.sublayers) {
            if (![layer isMemberOfClass:CALayer.class]) continue;
            id value = layer.contents;
            if (!value || CFGetTypeID((__bridge CFTypeRef)value) != IOSurfaceGetTypeID()) continue;
            IOSurfaceRef surface = (__bridge IOSurfaceRef)value;
            for (int i = 0; i < count; i++) if (held[i] == surface) return;
            held[count++] = (IOSurfaceRef)CFRetain(surface);
            IOSurfaceIncrementUseCount(surface);
            return;
        }
    });
    return count;
}

void releasePlayerFrames(void) {
    while (count) {
        IOSurfaceRef surface = held[--count];
        IOSurfaceDecrementUseCount(surface);
        CFRelease(surface);
    }
}

int samplePlayerWindow(uint32_t *pixels, int width, int height) {
    @autoreleasepool {
        __block CGWindowID window = kCGNullWindowID;
        dispatch_sync(dispatch_get_main_queue(), ^{
            window = (CGWindowID)playerWindow().windowNumber;
        });
        if (window == kCGNullWindowID) return -1;
        CGImageRef image = CGWindowListCreateImage(CGRectNull, kCGWindowListOptionIncludingWindow,
            window, kCGWindowImageBoundsIgnoreFraming | kCGWindowImageNominalResolution);
        if (!image) return 0;
        CGColorSpaceRef rgb = CGColorSpaceCreateDeviceRGB();
        CGContextRef context = CGBitmapContextCreate(pixels, width, height, 8, width * 4, rgb,
            kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst);
        CGColorSpaceRelease(rgb);
        if (context) {
            CGContextDrawImage(context, CGRectMake(0, 0, width, height), image);
            CGContextRelease(context);
        }
        int result = context ? (int)CGImageGetWidth(image) : 0;
        CGImageRelease(image);
        return result;
    }
}
