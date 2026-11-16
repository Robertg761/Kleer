Desktop stand-ins for the handful of Android/AndroidX APIs that shared Kleer sources call. Each one keeps the
same package and signature the Android code compiles against, and implements only what Kleer uses, so the shared
files compile unchanged on the desktop. Anything larger is a desktop override under ../../overrides instead.
