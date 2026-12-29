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

// Hold every directly presented surface until the renderer switches to Metal.
// WindowServer can already be holding some, so we may see fewer than eight.
static IOSurfaceRef held[8];
static int count;
int holdUntilMetal(void) {
    __block BOOL switched = NO;
    dispatch_sync(dispatch_get_main_queue(), ^{
        for (CALayer *layer in playerWindow().contentView.layer.sublayers) {
            if (![layer isMemberOfClass:CALayer.class]) continue;
            id value = layer.contents;
            if (!value || CFGetTypeID((__bridge CFTypeRef)value) != IOSurfaceGetTypeID()) continue;
            for (CALayer *child in layer.sublayers) {
                if ([child isKindOfClass:CAMetalLayer.class]) {
                    switched = YES;
                    return;
                }
            }
            if (count == sizeof(held) / sizeof(*held)) return;
            IOSurfaceRef surface = (__bridge IOSurfaceRef)value;
            for (int i = 0; i < count; i++) if (held[i] == surface) return;
            held[count++] = (IOSurfaceRef)CFRetain(surface);
            IOSurfaceIncrementUseCount(surface);
            return;
        }
    });
    return switched;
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
        __block int points = 0;
        dispatch_sync(dispatch_get_main_queue(), ^{
            NSWindow *player = playerWindow();
            window = (CGWindowID)player.windowNumber;
            // A window snapshot can include a compositor scale transform.
            // AWT sizes are in points, independent of the captured image size.
            points = (int)NSWidth(player.contentView.bounds);
        });
        if (window == kCGNullWindowID) return -1;
        CGImageRef image = CGWindowListCreateImage(CGRectNull, kCGWindowListOptionIncludingWindow,
            window, kCGWindowImageBoundsIgnoreFraming | kCGWindowImageNominalResolution);
        if (!image) return 0;
        CGColorSpaceRef rgb = CGColorSpaceCreateDeviceRGB();
        CGContextRef context = CGBitmapContextCreate(pixels, width, height, 8, width * 4, rgb,
            kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst);
        CGColorSpaceRelease(rgb);
        if (!context) { CGImageRelease(image); return 0; }
        CGContextDrawImage(context, CGRectMake(0, 0, width, height), image);
        CGContextRelease(context);
        CGImageRelease(image);
        return points;
    }
}
