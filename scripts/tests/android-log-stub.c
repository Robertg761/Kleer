/* Desktop JNI test adapter only: Android's log API is absent from glibc.
 * It does not replace core behavior and is never packaged into Android APKs. */
int __android_log_write(int priority, const char *tag, const char *text) {
    (void)priority; (void)tag; (void)text;
    return 0;
}
