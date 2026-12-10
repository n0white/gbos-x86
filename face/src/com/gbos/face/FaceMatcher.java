package com.gbos.face;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.media.FaceDetector;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Extracts an 8x8 spatial x 16-bin luminance histogram (1024 floats)
 * from a detected face crop and compares templates via cosine similarity.
 * Binary format is compatible with user_10.dat from v11.
 */
public final class FaceMatcher {
    public static final int FEATURE_LEN = 1024;
    private static final int GRID = 8;
    private static final int BINS = 16;

    public static float[] extractFeatures(Bitmap bmp, FaceDetector.Face face) {
        PointF mid = new PointF();
        face.getMidPoint(mid);
        float eyeDist = face.eyesDistance();
        float half = Math.max(20.0f, eyeDist * 1.2f); // 2.4 * eyeDist box

        int bw = bmp.getWidth();
        int bh = bmp.getHeight();
        int left = Math.max(0, Math.round(mid.x - half));
        int top = Math.max(0, Math.round(mid.y - half));
        int right = Math.min(bw, Math.round(mid.x + half));
        int bottom = Math.min(bh, Math.round(mid.y + half));
        int w = Math.max(1, right - left);
        int h = Math.max(1, bottom - top);

        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, left, top, w, h);

        float[] hist = new float[FEATURE_LEN];
        int[] counts = new int[GRID * GRID];

        for (int y = 0; y < h; y++) {
            int gy = Math.min(GRID - 1, (y * GRID) / h);
            for (int x = 0; x < w; x++) {
                int gx = Math.min(GRID - 1, (x * GRID) / w);
                int c = pixels[y * w + x];
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int luma = (77 * r + 150 * g + 29 * b) >> 8;
                int bin = Math.min(BINS - 1, luma >> 4);
                int cell = gy * GRID + gx;
                hist[cell * BINS + bin] += 1.0f;
                counts[cell]++;
            }
        }

        for (int cell = 0; cell < GRID * GRID; cell++) {
            int cnt = counts[cell];
            if (cnt > 0) {
                int base = cell * BINS;
                for (int k = 0; k < BINS; k++) {
                    hist[base + k] /= cnt;
                }
            }
        }
        return hist;
    }

    public static float compare(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0.0f;
        double dot = 0.0, na = 0.0, nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na <= 0.0 || nb <= 0.0) return 0.0f;
        return (float) (dot / (Math.sqrt(na) * Math.sqrt(nb)));
    }

    public static float[] loadTemplate(File file) {
        if (file == null || !file.exists()) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            int len = in.readInt();
            if (len <= 0 || len > 8192) return null;
            float[] f = new float[len];
            for (int i = 0; i < len; i++) f[i] = in.readFloat();
            return f;
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static boolean saveTemplate(File file, float[] data) {
        if (file == null || data == null) return false;
        try {
            File p = file.getParentFile();
            if (p != null) p.mkdirs();
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(file))) {
                out.writeInt(data.length);
                for (float v : data) out.writeFloat(v);
            }
            return true;
        } catch (IOException e) {
            e.printStackTrace();
            return false;
        }
    }
}
