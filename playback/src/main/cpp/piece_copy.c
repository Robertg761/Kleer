#include <jni.h>
#include <stdint.h>

#define MAX_PIECE_BYTES (32 * 1024 * 1024)

/* Only the alert callback can guarantee this live pointer covers length bytes. */
JNIEXPORT jbyteArray JNICALL
Java_app_kleer_playback_torrent_NativePieceCopy_copyInto(
        JNIEnv *env, jobject self, jlong pointer, jint length, jbyteArray destination) {
    (void) self;
    /* A signed jlong transports pointer bits; Android may tag 64-bit heap pointers. */
    const uint64_t address = (uint64_t) pointer;
    int invalid = address == 0 || length < 0 || length > MAX_PIECE_BYTES;
#if UINTPTR_MAX < UINT64_MAX
    invalid = invalid || address > (uint64_t) UINTPTR_MAX;
#endif
    if (invalid || (destination != NULL && (*env)->GetArrayLength(env, destination) != length)) {
        jclass error = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        if (error != NULL) {
            (*env)->ThrowNew(env, error, "Expected a live alert and matching buffer size in 0..32 MiB");
            (*env)->DeleteLocalRef(env, error);
        }
        return NULL;
    }
    jbyteArray owned = destination != NULL ? destination : (*env)->NewByteArray(env, length);
    if (owned == NULL) return NULL; /* Propagate the pending allocation exception. */
    if (length != 0) {
        (*env)->SetByteArrayRegion(env, owned, 0, length, (const jbyte *) (uintptr_t) address);
        if ((*env)->ExceptionCheck(env)) return NULL;
    }
    return owned;
}
