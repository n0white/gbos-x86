package com.gbos.face;

public class FaceCam {
    static {
        String p = "/postinstall/gbos/face/libfacecam.so";
        if (new java.io.File(p).exists()) {
            System.load(p);
        } else {
            System.load("/data/local/tmp/libfacecam.so");
        }
    }

    public static native boolean openCamera(String dev);
    public static native void closeCamera();
    public static native void setEnrollPreview(boolean enabled);
    public static native boolean grabFrameRgb565(short[] buffer);
    public static native boolean hasEmbeddingModel();
    public static native float[] extractEmbedding(short[] rgb565, float[] boxOut);
}
