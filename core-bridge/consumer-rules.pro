# The upstream bridge looks these names/method signatures up from Rust JNI.
-keep class com.stremio.core.Core { *; }
-keep interface com.stremio.core.Storage { *; }
-keep class com.stremio.core.Storage$** { *; }
-keepclassmembers class * implements com.stremio.core.Storage { *; }
