# JNI resolves these exact class and method names. Retain upstream SWIG JNI too.
-keep class org.libtorrent4j.swig.libtorrent_jni { *; }
# SWIG director callbacks are looked up from native code by full signature, so their parameter classes keep their names.
-keep class org.libtorrent4j.swig.** { *; }
-keep class app.kleer.playback.torrent.NativePieceCopy { *; }

# Media3 FFmpeg extension (vendor/media3-decoder-ffmpeg/proguard-rules.txt). DefaultRenderersFactory
# creates FfmpegAudioRenderer by reflection; media3-exoplayer's own rules keep that constructor.
-keepclasseswithmembernames class androidx.media3.decoder.ffmpeg.** {
    native <methods>;
}
-keep, includedescriptorclasses class androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder {
  private java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}
