package com.stremio.core;

// Run this source file with the packaging JDK before including a cross-built core.
class Core {
    private static native long revisionNative();
    public static void main(String[] args) {
        System.load(new java.io.File(args[0]).getAbsolutePath());
        System.out.println("Windows JNI core loaded, revision " + revisionNative());
    }
}
