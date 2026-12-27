// Sparkle belongs to AppKit's main thread. Compose and JNA call in from the
// Swing event thread, which must never block waiting for AppKit (or vice versa).
#import <Cocoa/Cocoa.h>
#import <Sparkle/Sparkle.h>

typedef void (*KleerUpdateStatus)(int canCheck, int automatic);

@interface KleerUpdates : NSObject <SPUStandardUserDriverDelegate>
@property(nonatomic, strong) SPUUpdater *updater;
@property(nonatomic) KleerUpdateStatus status;
@property(nonatomic) BOOL playerVisible;
@property(nonatomic) BOOL deferred;
@end

@implementation KleerUpdates

- (void)observeValueForKeyPath:(NSString *)path ofObject:(id)object
                        change:(NSDictionary *)change context:(void *)context {
    self.status(self.updater.canCheckForUpdates, self.updater.automaticallyChecksForUpdates);
}

// Defer the actual prompt, including checks that finished after playback started.
// Sparkle still handles every user-initiated check and all installation UI.
- (BOOL)supportsGentleScheduledUpdateReminders { return YES; }

- (BOOL)standardUserDriverShouldHandleShowingScheduledUpdate:(SUAppcastItem *)item
                                        andInImmediateFocus:(BOOL)focus {
    return !self.playerVisible;
}

- (void)standardUserDriverWillHandleShowingUpdate:(BOOL)handled forUpdate:(SUAppcastItem *)item
                                           state:(SPUUserUpdateState *)state {
    self.deferred = !handled;
}

- (void)standardUserDriverWillFinishUpdateSession { self.deferred = NO; }
@end

// One updater for the life of the app. The standard driver references its delegate weakly.
static KleerUpdates *updates;

void kleerUpdatesStart(KleerUpdateStatus status) {
    dispatch_async(dispatch_get_main_queue(), ^{
        NSBundle *bundle = NSBundle.mainBundle;
        NSNumber *readOnly = nil;
        [bundle.bundleURL getResourceValue:&readOnly forKey:NSURLVolumeIsReadOnlyKey error:nil];
        if (readOnly.boolValue) {
            status(-2, 0);
            return;
        }
        updates = [KleerUpdates new];
        updates.status = status;
        SPUStandardUserDriver *driver = [[SPUStandardUserDriver alloc] initWithHostBundle:bundle delegate:updates];
        SPUUpdater *updater = [[SPUUpdater alloc] initWithHostBundle:bundle applicationBundle:bundle
                                                        userDriver:driver delegate:nil];
        if (![updater startUpdater:nil]) {
            status(-1, 0);
            return;
        }
        updates.updater = updater;
        [updater addObserver:updates forKeyPath:@"canCheckForUpdates" options:NSKeyValueObservingOptionInitial context:NULL];
        [updater addObserver:updates forKeyPath:@"automaticallyChecksForUpdates" options:0 context:NULL];
    });
}

void kleerUpdatesCheck(void) {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (updates.updater.canCheckForUpdates) [updates.updater checkForUpdates];
    });
}

void kleerUpdatesAutomatic(int enabled) {
    dispatch_async(dispatch_get_main_queue(), ^{
        updates.updater.automaticallyChecksForUpdates = enabled != 0;
    });
}

void kleerUpdatesPlayerVisible(int visible) {
    dispatch_async(dispatch_get_main_queue(), ^{
        updates.playerVisible = visible != 0;
        if (!visible && updates.deferred && updates.updater.canCheckForUpdates) {
            updates.deferred = NO;
            [updates.updater checkForUpdates];
        }
    });
}
