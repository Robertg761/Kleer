// libmpv draws directly into an IOSurface shared with Core Animation. Only the
// renderer thread owns the CGL context. The AWT thread connects the window,
// never waits for a video frame, and never needs to make a GL context current.
#define GL_SILENCE_DEPRECATION
#import <Foundation/Foundation.h>
#import <IOSurface/IOSurface.h>
#import <Metal/Metal.h>
#import <OpenGL/OpenGL.h>
#import <OpenGL/gl3.h>
#import <OpenGL/CGLIOSurface.h>
#import <QuartzCore/QuartzCore.h>
#import <dlfcn.h>
#import <stdatomic.h>
#import <jawt_md.h>

// The bundled image ships libmpv without headers. This is the public ABI from
// mpv/render.h and mpv/render_gl.h (client API 2), like LibMpv in Mpv.kt.
typedef struct { int type; void *data; } RenderParam;
typedef struct { void *(*getProcAddress)(void *, const char *); void *context; } GLInit;
typedef struct { int fbo, width, height, format; } GLTarget;
extern int mpv_render_context_create(void **result, void *player, RenderParam *params);
extern int mpv_render_context_render(void *context, RenderParam *params);
extern void mpv_render_context_free(void *context);
extern void mpv_render_context_set_update_callback(void *context, void (*callback)(void *), void *data);
enum { API_TYPE = 1, OPENGL_INIT = 2, OPENGL_FBO = 3 };

#define JNI(name) Java_app_kleer_desktop_mpv_MacGpu_##name
#define MAX_SURFACES 8

typedef struct {
    IOSurfaceRef surface;
    GLuint texture, fbo;
} Frame;

typedef struct {
    CGLContextObj gl;
    void *mpv;
    dispatch_semaphore_t updates;
    atomic_bool pending;
    CFTypeRef layer;
    Frame frames[MAX_SURFACES];
    int front, poolSize;
    CAMetalLayer *presenter;
    id<MTLCommandQueue> queue;
    id<MTLTexture> source;
} Video;

static void *glFunction(void *unused, const char *name) {
    return dlsym(RTLD_DEFAULT, name);
}

static void releaseFrame(Frame *frame) {
    if (frame->fbo) glDeleteFramebuffers(1, &frame->fbo);
    if (frame->texture) glDeleteTextures(1, &frame->texture);
    if (frame->surface) CFRelease(frame->surface);
    *frame = (Frame){0};
}

static bool prepareFrame(Frame *frame, int w, int h) {
    if (frame->surface && IOSurfaceGetWidth(frame->surface) == w &&
        IOSurfaceGetHeight(frame->surface) == h) return true;
    releaseFrame(frame);
    NSDictionary *properties = @{
        (id)kIOSurfaceWidth: @(w), (id)kIOSurfaceHeight: @(h),
        (id)kIOSurfaceBytesPerElement: @4, (id)kIOSurfacePixelFormat: @((uint32_t)'BGRA')
    };
    frame->surface = IOSurfaceCreate((__bridge CFDictionaryRef)properties);
    if (!frame->surface) return false;
    glGenTextures(1, &frame->texture);
    glBindTexture(GL_TEXTURE_RECTANGLE, frame->texture);
    CGLError result = CGLTexImageIOSurface2D(CGLGetCurrentContext(), GL_TEXTURE_RECTANGLE,
        GL_RGBA8, w, h, GL_BGRA, GL_UNSIGNED_INT_8_8_8_8_REV, frame->surface, 0);
    glBindTexture(GL_TEXTURE_RECTANGLE, 0);
    glGenFramebuffers(1, &frame->fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, frame->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_RECTANGLE, frame->texture, 0);
    bool ready = result == kCGLNoError && glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (!ready) releaseFrame(frame);
    return ready;
}

// mpv calls this with its internal lock held. Keep the native thread out of the JVM,
// and leave at most one notification pending if the renderer is already busy.
static void videoChanged(void *data) {
    Video *video = data;
    if (!atomic_exchange(&video->pending, true)) dispatch_semaphore_signal(video->updates);
}

static void dispose(Video *video) {
    if (video->mpv) {
        mpv_render_context_set_update_callback(video->mpv, NULL, NULL);
        mpv_render_context_free(video->mpv);
    }
    video->updates = nil;
    video->source = nil;
    video->queue = nil;
    video->presenter = nil;
    for (int i = 0; i < video->poolSize; i++) releaseFrame(&video->frames[i]);
    if (video->layer) {
        CALayer *layer = CFBridgingRelease(video->layer);
        dispatch_async(dispatch_get_main_queue(), ^{ [layer removeFromSuperlayer]; });
    }
    CGLSetCurrentContext(NULL);
    CGLReleaseContext(video->gl);
    free(video);
}

// Called once on a new, dedicated render thread. Leave this GL context current
// there for *all* mpv_render_* entry points, including update and shutdown.
JNIEXPORT jlong JNICALL JNI(open)(JNIEnv *env, jobject self, jlong player) {
    @autoreleasepool {
        CGLPixelFormatAttribute attributes[] = {
            kCGLPFAOpenGLProfile, (CGLPixelFormatAttribute)kCGLOGLPVersion_3_2_Core,
            kCGLPFAAccelerated, kCGLPFAAllowOfflineRenderers, 0
        };
        CGLPixelFormatObj format = NULL;
        GLint count;
        if (CGLChoosePixelFormat(attributes, &format, &count) != kCGLNoError || !format) return 0;
        CGLContextObj gl = NULL;
        CGLError result = CGLCreateContext(format, NULL, &gl);
        CGLReleasePixelFormat(format);
        if (result != kCGLNoError || !gl) return 0;
        if (CGLSetCurrentContext(gl) != kCGLNoError) { CGLReleaseContext(gl); return 0; }

        Video *video = calloc(1, sizeof(Video));
        if (!video) { CGLSetCurrentContext(NULL); CGLReleaseContext(gl); return 0; }
        video->gl = gl;
        video->front = -1;
        video->poolSize = 3;
        GLInit init = {glFunction, NULL};
        RenderParam params[] = {{API_TYPE, "opengl"}, {OPENGL_INIT, &init}, {0}};
        // Verify a real render target before committing to this backend.
        if (!prepareFrame(&video->frames[0], 16, 16) ||
            mpv_render_context_create(&video->mpv, (void *)player, params) < 0) {
            dispose(video);
            return 0;
        }
        // The render thread has no run loop to commit an implicit transaction.
        // Even the initial property changes must be inside an explicit one or
        // every subsequent frame is nested in a transaction that never commits.
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        CALayer *layer = [CALayer layer];
        layer.opaque = YES;
        layer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
        video->layer = CFBridgingRetain(layer);
        [CATransaction commit];
        video->updates = dispatch_semaphore_create(0);
        atomic_init(&video->pending, false);
        mpv_render_context_set_update_callback(video->mpv, videoChanged, video);
        return (jlong)video;
    }
}

JNIEXPORT jlong JNICALL JNI(context)(JNIEnv *env, jobject self, jlong pointer) {
    return (jlong)((Video *)pointer)->mpv;
}

JNIEXPORT void JNICALL JNI(awaitUpdate)(JNIEnv *env, jobject self, jlong pointer) {
    Video *video = (Video *)pointer;
    dispatch_semaphore_wait(video->updates, DISPATCH_TIME_FOREVER);
    atomic_store(&video->pending, false);
}

JNIEXPORT void JNICALL JNI(wake)(JNIEnv *env, jobject self, jlong pointer) {
    videoChanged((Video *)pointer);
}

// Grab a strong reference while the Canvas peer is locked, then release JAWT
// immediately. Never synchronously dispatch to AppKit from the AWT thread.
JNIEXPORT jboolean JNICALL JNI(attach)(JNIEnv *env, jobject self, jlong pointer, jobject canvas) {
    @autoreleasepool {
        CALayer *layer = (__bridge CALayer *)((Video *)pointer)->layer;
        CALayer *window = nil;
        if (canvas) {
            JAWT awt = {.version = JAWT_VERSION_9};
            if (!JAWT_GetAWT(env, &awt)) return JNI_FALSE;
            JAWT_DrawingSurface *ds = awt.GetDrawingSurface(env, canvas);
            if (!ds) return JNI_FALSE;
            if (!(ds->Lock(ds) & JAWT_LOCK_ERROR)) {
                JAWT_DrawingSurfaceInfo *info = ds->GetDrawingSurfaceInfo(ds);
                if (info) {
                    id<JAWT_SurfaceLayers> layers = (__bridge id<JAWT_SurfaceLayers>)info->platformInfo;
                    window = layers.windowLayer;
                    ds->FreeDrawingSurfaceInfo(info);
                }
                ds->Unlock(ds);
            }
            awt.FreeDrawingSurface(ds);
        }
        dispatch_async(dispatch_get_main_queue(), ^{
            [CATransaction begin];
            [CATransaction setDisableActions:YES];
            [layer removeFromSuperlayer];
            if (window) {
                layer.frame = window.bounds;
                [window addSublayer:layer];
            }
            [CATransaction commit];
        });
        return window != nil;
    }
}

// AWT measures down from the top of the content area. The JDK window layer
// measures up from the bottom. Leave space for any warning above the player.
JNIEXPORT void JNICALL JNI(place)(JNIEnv *env, jobject self, jlong pointer, jint x, jint y, jint w, jint h) {
    CALayer *layer = (__bridge CALayer *)((Video *)pointer)->layer;
    dispatch_async(dispatch_get_main_queue(), ^{
        CALayer *window = layer.superlayer;
        if (!window) return;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        layer.frame = CGRectMake(x, window.bounds.size.height - y - h, w, h);
        [CATransaction commit];
    });
}

// WindowServer can retain the entire triple buffer during resizing or capture.
// Reuse a free surface first, then grow only under pressure. Never overwrite a
// picture still in use or allocate an unlimited queue behind a slow compositor.
static int nextFrame(Video *video) {
    if (video->presenter) return 0;
    for (int i = 1; i <= video->poolSize; i++) {
        int index = (video->front + i) % video->poolSize;
        IOSurfaceRef surface = video->frames[index].surface;
        if (index != video->front && (!surface || !IOSurfaceIsInUse(surface))) return index;
    }
    return video->poolSize < MAX_SURFACES ? video->poolSize++ : -1;
}

// WindowServer can retain *every* directly presented surface indefinitely. Dropping
// frames until one becomes free then freezes the picture. Keep the fast path until
// that happens, then use one private GL target and Metal's bounded drawable queue
// for the rest of this player. The compositor still owns any pictures it retained.
static bool startMetal(Video *video) {
    id<MTLDevice> device = MTLCreateSystemDefaultDevice();
    video->queue = [device newCommandQueue];
    if (!video->queue) return false;

    CALayer *parent = (__bridge CALayer *)video->layer;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    CAMetalLayer *layer = [CAMetalLayer layer];
    layer.device = device;
    layer.opaque = YES;
    layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
    layer.maximumDrawableCount = 3;
    layer.framebufferOnly = NO; // The blit encoder writes the drawable.
    layer.frame = parent.bounds;
    layer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
    // Leave the last picture behind the drawable until the first blit arrives.
    [parent addSublayer:layer];
    [CATransaction commit];
    video->presenter = layer;

    for (int i = 0; i < video->poolSize; i++) releaseFrame(&video->frames[i]);
    video->poolSize = 1;
    video->front = -1;
    return true;
}

static id<CAMetalDrawable> nextDrawable(Video *video, IOSurfaceRef surface, int w, int h) {
    CAMetalLayer *layer = video->presenter;
    if (video->source.iosurface != surface) {
        MTLTextureDescriptor *spec = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:layer.pixelFormat
            width:w height:h mipmapped:NO];
        spec.storageMode = MTLStorageModeShared;
        video->source = [layer.device newTextureWithDescriptor:spec iosurface:surface plane:0];
        if (!video->source) return nil;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        layer.drawableSize = CGSizeMake(w, h);
        [CATransaction commit];
    }
    return [layer nextDrawable];
}

JNIEXPORT jboolean JNICALL JNI(draw)(JNIEnv *env, jobject self, jlong pointer, jint w, jint h) {
    @autoreleasepool {
        Video *video = (Video *)pointer;
        int index = nextFrame(video);
        if (index < 0) {
            if (!startMetal(video)) return JNI_FALSE;
            index = 0;
        }
        Frame *frame = &video->frames[index];
        if (!prepareFrame(frame, w, h)) return JNI_FALSE;
        id<CAMetalDrawable> drawable = nil;
        if (video->presenter) {
            drawable = nextDrawable(video, frame->surface, w, h);
            if (!drawable || drawable.texture.width != w || drawable.texture.height != h) return JNI_FALSE;
        }
        GLTarget target = {(int)frame->fbo, w, h, GL_RGBA8};
        RenderParam params[] = {{OPENGL_FBO, &target}, {0}};
        if (mpv_render_context_render(video->mpv, params) < 0) return JNI_FALSE;
        glFinish();
        video->front = index;
        if (drawable) {
            id<MTLCommandBuffer> command = [video->queue commandBuffer];
            id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
            [blit copyFromTexture:video->source toTexture:drawable.texture];
            [blit endEncoding];
            [command presentDrawable:drawable];
            [command commit];
            // Only the render thread waits. GL can reuse its one source once Metal has read it.
            [command waitUntilCompleted];
            return JNI_TRUE;
        }
        CALayer *layer = (__bridge CALayer *)video->layer;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        layer.contents = (__bridge id)frame->surface;
        [CATransaction commit];
        return JNI_TRUE;
    }
}

// Used only for offscreen tests or when JAWT cannot attach a window layer.
JNIEXPORT void JNICALL JNI(copy)(JNIEnv *env, jobject self, jlong pointer, jintArray pixels) {
    Video *video = (Video *)pointer;
    if (video->front < 0) return;
    IOSurfaceRef surface = video->frames[video->front].surface;
    size_t w = IOSurfaceGetWidth(surface), h = IOSurfaceGetHeight(surface);
    if (w * h != (*env)->GetArrayLength(env, pixels)) return;
    if (IOSurfaceLock(surface, kIOSurfaceLockReadOnly, NULL) != kIOReturnSuccess) return;
    size_t stride = IOSurfaceGetBytesPerRow(surface);
    const char *base = IOSurfaceGetBaseAddress(surface);
    if (stride == w * sizeof(jint)) {
        (*env)->SetIntArrayRegion(env, pixels, 0, w * h, (const jint *)base);
    } else {
        for (size_t row = 0; row < h; row++) {
            (*env)->SetIntArrayRegion(env, pixels, row * w, w, (const jint *)(base + row * stride));
        }
    }
    IOSurfaceUnlock(surface, kIOSurfaceLockReadOnly, NULL);
}

JNIEXPORT void JNICALL JNI(close)(JNIEnv *env, jobject self, jlong pointer) {
    @autoreleasepool { dispose((Video *)pointer); }
}
