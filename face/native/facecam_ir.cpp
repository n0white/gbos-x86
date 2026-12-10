#include <jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <dirent.h>
#include <errno.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <linux/media.h>
#include <linux/videodev2.h>
#include <linux/v4l2-subdev.h>
#include <android/log.h>

#include "onnxruntime_c_api.h"

#define LOGI(...) do { printf(__VA_ARGS__); printf("\n"); fflush(stdout); } while(0)

#define OUT_W 640
#define OUT_H 480
#define IR_W 644
#define IR_H 604
#define NUM_BUFS 4

#ifndef MEDIA_BUS_FMT_Y8_1X8
#define MEDIA_BUS_FMT_Y8_1X8 0x2001
#endif
#ifndef MEDIA_BUS_FMT_SGRBG8_1X8
#define MEDIA_BUS_FMT_SGRBG8_1X8 0x3002
#endif
#ifndef V4L2_CID_DIGITAL_GAIN
#define V4L2_CID_DIGITAL_GAIN 0x009f0905
#endif

// ---------------- Camera state ----------------
struct Buf { void *start; size_t len; };
static int g_cap_fd = -1;
static Buf g_bufs[NUM_BUFS];
static int g_num_bufs = 0;
static int g_cap_w = IR_W, g_cap_h = IR_H, g_cap_stride = IR_W;
static int g_ir_frame_idx = 0;
static volatile int g_enroll_preview = 0;
static uint32_t g_preview_seq = 0;
static int g_is_ir = 0;
static int g_fallback_open = 0;
static int g_ir_flip_180 = 0;
static uint32_t g_link_csi2 = 0, g_link_isys = 0;
static uint16_t g_link_src_pad = 1, g_link_dst_pad = 0;

static void set_media_link(const char *media_dev, uint32_t src_ent, uint16_t src_pad,
                           uint32_t dst_ent, uint16_t dst_pad, bool enable) {
    if (!src_ent || !dst_ent) return;
    int mfd = open(media_dev, O_RDWR);
    if (mfd < 0) return;
    struct media_link_desc link;
    memset(&link, 0, sizeof(link));
    link.source.entity = src_ent;
    link.source.index = src_pad;
    link.source.flags = MEDIA_PAD_FL_SOURCE;
    link.sink.entity = dst_ent;
    link.sink.index = dst_pad;
    link.sink.flags = MEDIA_PAD_FL_SINK;
    link.flags = enable ? MEDIA_LNK_FL_ENABLED : 0;
    ioctl(mfd, MEDIA_IOC_SETUP_LINK, &link);
    close(mfd);
}

static int find_v4l_dev_by_major_minor(uint32_t maj, uint32_t min, char *out, size_t out_sz) {
    DIR *d = opendir("/sys/class/video4linux");
    if (!d) return -1;
    struct dirent *de;
    char target[32];
    snprintf(target, sizeof(target), "%u:%u", maj, min);
    while ((de = readdir(d)) != NULL) {
        if (de->d_name[0] == '.') continue;
        char p[256], buf[64];
        snprintf(p, sizeof(p), "/sys/class/video4linux/%s/dev", de->d_name);
        FILE *f = fopen(p, "r");
        if (!f) continue;
        if (fgets(buf, sizeof(buf), f)) {
            char *nl = strchr(buf, '\n');
            if (nl) *nl = 0;
            if (strcmp(buf, target) == 0) {
                snprintf(out, out_sz, "/dev/%s", de->d_name);
                fclose(f);
                closedir(d);
                return 0;
            }
        }
        fclose(f);
    }
    closedir(d);
    return -1;
}

static int open_ir_camera() {
    const char *media_dev = "/dev/media0";
    int mfd = open(media_dev, O_RDWR);
    if (mfd < 0) return -1;

    struct media_entity_desc ents[64];
    int n_ents = 0;
    uint32_t vd_id = 0, csi2_id = 0, isys_id = 0;
    char vd_dev[64] = {0}, csi2_dev[64] = {0}, isys_dev[64] = {0};

    struct media_entity_desc ent;
    memset(&ent, 0, sizeof(ent));
    ent.id = MEDIA_ENT_ID_FLAG_NEXT;
    while (n_ents < 64 && ioctl(mfd, MEDIA_IOC_ENUM_ENTITIES, &ent) == 0) {
        ents[n_ents++] = ent;
        if (strncmp(ent.name, "vd55g0", 6) == 0) {
            vd_id = ent.id;
            find_v4l_dev_by_major_minor(ent.dev.major, ent.dev.minor, vd_dev, sizeof(vd_dev));
        }
        ent.id |= MEDIA_ENT_ID_FLAG_NEXT;
    }
    if (!vd_id || !vd_dev[0]) {
        close(mfd);
        return -1;
    }

    // Enumerate links from vd55g0 -> CSI2 -> ISYS Capture
    for (int i = 0; i < n_ents; i++) {
        if (ents[i].id != vd_id) continue;
        struct media_links_enum le;
        struct media_pad_desc pads[8];
        struct media_link_desc links[16];
        memset(&le, 0, sizeof(le));
        le.entity = vd_id;
        le.pads = pads;
        le.links = links;
        if (ioctl(mfd, MEDIA_IOC_ENUM_LINKS, &le) == 0) {
            for (uint32_t k = 0; k < ents[i].links; k++) {
                if (links[k].source.entity == vd_id) {
                    csi2_id = links[k].sink.entity;
                    break;
                }
            }
        }
    }
    if (!csi2_id) { close(mfd); return -1; }

    for (int i = 0; i < n_ents; i++) {
        if (ents[i].id != csi2_id) continue;
        find_v4l_dev_by_major_minor(ents[i].dev.major, ents[i].dev.minor, csi2_dev, sizeof(csi2_dev));
        struct media_links_enum le;
        struct media_pad_desc pads[8];
        struct media_link_desc links[16];
        memset(&le, 0, sizeof(le));
        le.entity = csi2_id;
        le.pads = pads;
        le.links = links;
        if (ioctl(mfd, MEDIA_IOC_ENUM_LINKS, &le) == 0) {
            for (uint32_t k = 0; k < ents[i].links; k++) {
                if (links[k].source.entity == csi2_id && links[k].source.index == 1) {
                    isys_id = links[k].sink.entity;
                    g_link_src_pad = links[k].source.index;
                    g_link_dst_pad = links[k].sink.index;
                    break;
                }
            }
        }
    }
    if (!isys_id) { close(mfd); return -1; }

    for (int i = 0; i < n_ents; i++) {
        if (ents[i].id == isys_id) {
            find_v4l_dev_by_major_minor(ents[i].dev.major, ents[i].dev.minor, isys_dev, sizeof(isys_dev));
            break;
        }
    }
    close(mfd);
    if (!csi2_dev[0] || !isys_dev[0]) return -1;

    set_media_link(media_dev, csi2_id, g_link_src_pad, isys_id, g_link_dst_pad, true);
    g_link_csi2 = csi2_id;
    g_link_isys = isys_id;

    // Try Y8_1X8 first, fallback SGRBG8_1X8
    uint32_t mbus_candidates[2] = { MEDIA_BUS_FMT_Y8_1X8, MEDIA_BUS_FMT_SGRBG8_1X8 };
    uint32_t pix_candidates[2]  = { V4L2_PIX_FMT_GREY, v4l2_fourcc('G','R','B','G') };
    int chosen_idx = -1;

    for (int try_idx = 0; try_idx < 2; try_idx++) {
        int sfd = open(vd_dev, O_RDWR);
        if (sfd >= 0) {
            struct v4l2_subdev_format sf;
            memset(&sf, 0, sizeof(sf));
            sf.which = V4L2_SUBDEV_FORMAT_ACTIVE;
            sf.pad = 0;
            sf.format.width = IR_W;
            sf.format.height = IR_H;
            sf.format.code = mbus_candidates[try_idx];
            sf.format.field = V4L2_FIELD_NONE;
            ioctl(sfd, VIDIOC_SUBDEV_S_FMT, &sf);

            struct v4l2_control ctrl;
            memset(&ctrl, 0, sizeof(ctrl));
            ctrl.id = V4L2_CID_DIGITAL_GAIN;
            ctrl.value = 256;
            ioctl(sfd, VIDIOC_S_CTRL, &ctrl);
            close(sfd);
        }

        int cfd = open(csi2_dev, O_RDWR);
        if (cfd >= 0) {
            for (int pad = 0; pad <= 1; pad++) {
                struct v4l2_subdev_format sf;
                memset(&sf, 0, sizeof(sf));
                sf.which = V4L2_SUBDEV_FORMAT_ACTIVE;
                sf.pad = pad;
                sf.format.width = IR_W;
                sf.format.height = IR_H;
                sf.format.code = mbus_candidates[try_idx];
                sf.format.field = V4L2_FIELD_NONE;
                ioctl(cfd, VIDIOC_SUBDEV_S_FMT, &sf);
            }
            close(cfd);
        }

        int vfd = open(isys_dev, O_RDWR);
        if (vfd < 0) continue;
        struct v4l2_format fmt;
        memset(&fmt, 0, sizeof(fmt));
        fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        fmt.fmt.pix.width = IR_W;
        fmt.fmt.pix.height = IR_H;
        fmt.fmt.pix.pixelformat = pix_candidates[try_idx];
        fmt.fmt.pix.field = V4L2_FIELD_NONE;
        if (ioctl(vfd, VIDIOC_S_FMT, &fmt) < 0) {
            // Try BA81/GREY cross-match if SGRBG8 vs GREY
            fmt.fmt.pix.pixelformat = (try_idx == 0) ? v4l2_fourcc('G','R','B','G') : V4L2_PIX_FMT_GREY;
            if (ioctl(vfd, VIDIOC_S_FMT, &fmt) < 0) {
                close(vfd);
                continue;
            }
        }
        g_cap_w = fmt.fmt.pix.width;
        g_cap_h = fmt.fmt.pix.height;
        g_cap_stride = fmt.fmt.pix.bytesperline > 0 ? (int)fmt.fmt.pix.bytesperline : g_cap_w;

        struct v4l2_requestbuffers req;
        memset(&req, 0, sizeof(req));
        req.count = NUM_BUFS;
        req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        req.memory = V4L2_MEMORY_MMAP;
        if (ioctl(vfd, VIDIOC_REQBUFS, &req) < 0 || req.count == 0) {
            close(vfd);
            continue;
        }
        g_num_bufs = (int)req.count;
        if (g_num_bufs > NUM_BUFS) g_num_bufs = NUM_BUFS;
        bool map_ok = true;
        for (int i = 0; i < g_num_bufs; i++) {
            struct v4l2_buffer b;
            memset(&b, 0, sizeof(b));
            b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            b.memory = V4L2_MEMORY_MMAP;
            b.index = i;
            if (ioctl(vfd, VIDIOC_QUERYBUF, &b) < 0) { map_ok = false; break; }
            g_bufs[i].len = b.length;
            g_bufs[i].start = mmap(NULL, b.length, PROT_READ | PROT_WRITE, MAP_SHARED, vfd, b.m.offset);
            if (g_bufs[i].start == MAP_FAILED) { map_ok = false; break; }
            if (ioctl(vfd, VIDIOC_QBUF, &b) < 0) { map_ok = false; break; }
        }
        if (!map_ok) {
            close(vfd);
            continue;
        }
        enum v4l2_buf_type bt = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        if (ioctl(vfd, VIDIOC_STREAMON, &bt) == 0) {
            g_cap_fd = vfd;
            chosen_idx = try_idx;
            break;
        }
        for (int i = 0; i < g_num_bufs; i++) {
            if (g_bufs[i].start && g_bufs[i].start != MAP_FAILED) munmap(g_bufs[i].start, g_bufs[i].len);
            g_bufs[i].start = NULL;
        }
        close(vfd);
    }

    if (chosen_idx < 0) {
        set_media_link(media_dev, g_link_csi2, g_link_src_pad, g_link_isys, g_link_dst_pad, false);
        return -1;
    }

    g_is_ir = 1;
    g_ir_frame_idx = 0;
    // Check optional orientation file (/data/local/tmp/ir_flip)
    FILE *ff = fopen("/data/local/tmp/ir_flip", "r");
    if (ff) {
        int v = 0;
        if (fscanf(ff, "%d", &v) == 1) g_ir_flip_180 = (v != 0);
        fclose(ff);
    } else {
        g_ir_flip_180 = 0; // SMO55F0 IR sensor on Surface Laptop 7 is mounted upright (0 deg) front sensors are mounted 180° rotated like ov02c10
    }
    LOGI("[FaceCamIR] Opened IR sensor %s -> %s -> %s (%dx%d stride=%d flip180=%d)",
         vd_dev, csi2_dev, isys_dev, g_cap_w, g_cap_h, g_cap_stride, g_ir_flip_180);
    return 0;
}

static void close_ir_camera() {
    if (g_cap_fd >= 0) {
        enum v4l2_buf_type bt = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        ioctl(g_cap_fd, VIDIOC_STREAMOFF, &bt);
        for (int i = 0; i < g_num_bufs; i++) {
            if (g_bufs[i].start && g_bufs[i].start != MAP_FAILED) munmap(g_bufs[i].start, g_bufs[i].len);
            g_bufs[i].start = NULL;
        }
        close(g_cap_fd);
        g_cap_fd = -1;
    }
    if (g_link_csi2 && g_link_isys) {
        set_media_link("/dev/media0", g_link_csi2, g_link_src_pad, g_link_isys, g_link_dst_pad, false);
        g_link_csi2 = 0;
        g_link_isys = 0;
    }
    g_is_ir = 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gbos_face_FaceCam_openCamera(JNIEnv *env, jclass, jstring) {
    close_ir_camera();
    unlink("/tmp/cam_face_req");
    g_fallback_open = 0;
    if (open_ir_camera() == 0) {
        return JNI_TRUE;
    }
    // Fallback to surface-webcam RGB bridge if IR sensor unavailable
    int fd = open("/tmp/cam_face_req", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (fd >= 0) {
        close(fd);
        chmod("/tmp/cam_face_req", 0666);
        g_fallback_open = 1;
        LOGI("[FaceCamIR] IR sensor not ready, using RGB fallback /tmp/cam_face_req");
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_gbos_face_FaceCam_setEnrollPreview(JNIEnv *, jclass, jboolean enabled) {
    g_enroll_preview = enabled ? 1 : 0;
    if (!enabled) {
        unlink("/tmp/cam_ir_preview_active");
        unlink("/tmp/cam_ir_preview.bin");
        unlink("/tmp/cam_ir_preview.tmp");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_gbos_face_FaceCam_closeCamera(JNIEnv *, jclass) {
    close_ir_camera();
    if (g_fallback_open) {
        unlink("/tmp/cam_face_req");
        g_fallback_open = 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gbos_face_FaceCam_grabFrameRgb565(JNIEnv *env, jclass, jshortArray outArr) {
    if (!outArr || env->GetArrayLength(outArr) < OUT_W * OUT_H) return JNI_FALSE;

    if (g_is_ir && g_cap_fd >= 0) {
        struct v4l2_buffer buf;
        memset(&buf, 0, sizeof(buf));
        buf.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        buf.memory = V4L2_MEMORY_MMAP;
        if (ioctl(g_cap_fd, VIDIOC_DQBUF, &buf) < 0) return JNI_FALSE;

        const uint8_t *src = (const uint8_t *)g_bufs[buf.index].start;
        // Compute robust min/max (1st..99th percentile on subsampled pixels) for crisp IR contrast
        uint32_t hist[256] = {0};
        uint32_t total = 0;
        for (int y = 20; y < g_cap_h - 20; y += 4) {
            const uint8_t *row = src + y * g_cap_stride;
            for (int x = 20; x < g_cap_w - 20; x += 4) {
                hist[row[x]]++;
                total++;
            }
        }
        int p_lo = 0, p_hi = 255;
        uint32_t c = 0, lo_t = total / 100, hi_t = (total * 99) / 100;
        for (int i = 0; i < 256; i++) {
            c += hist[i];
            if (c >= lo_t) { p_lo = i; break; }
        }
        c = 0;
        for (int i = 0; i < 256; i++) {
            c += hist[i];
            if (c >= hi_t) { p_hi = i; break; }
        }
        if (g_ir_frame_idx < 3) {
            uint64_t sum = 0;
            for (int i = 0; i < 256; i++) sum += (uint64_t)i * hist[i];
            LOGI("[FaceCamIR] frame#%d p_lo=%d p_hi=%d mean=%.1f total=%u",
                 g_ir_frame_idx, p_lo, p_hi, total ? (double)sum / total : 0.0, total);
        }
        g_ir_frame_idx++;
        if (p_hi <= p_lo + 4) { p_lo = 0; p_hi = 255; }
        int range = p_hi - p_lo;

        jshort *dst = env->GetShortArrayElements(outArr, NULL);
        // Center-crop / scale 644x604 -> 640x480 preserving aspect ratio (crop 640x480 from 644x604)
        int crop_x = (g_cap_w - OUT_W) / 2;
        int crop_y = (g_cap_h - OUT_H) / 2;
        if (crop_x < 0) crop_x = 0;
        if (crop_y < 0) crop_y = 0;

        static uint8_t gray_pkt[16 + OUT_W * OUT_H];
        uint8_t *gray_px = gray_pkt + 16;
        int want_preview = g_enroll_preview;

        for (int y = 0; y < OUT_H; y++) {
            int sy = crop_y + (g_ir_flip_180 ? (OUT_H - 1 - y) : y);
            if (sy >= g_cap_h) sy = g_cap_h - 1;
            const uint8_t *srow = src + sy * g_cap_stride;
            jshort *drow = dst + y * OUT_W;
            uint8_t *grow = gray_px + y * OUT_W;
            for (int x = 0; x < OUT_W; x++) {
                int sx = crop_x + (g_ir_flip_180 ? (OUT_W - 1 - x) : x);
                if (sx >= g_cap_w) sx = g_cap_w - 1;
                int v = srow[sx];
                v = ((v - p_lo) * 255) / range;
                if (v < 0) v = 0; else if (v > 255) v = 255;
                if (want_preview) grow[x] = (uint8_t)v;
                uint16_t rgb565 = (uint16_t)(((v >> 3) << 11) | ((v >> 2) << 5) | (v >> 3));
                drow[x] = (jshort)rgb565;
            }
        }
        if (want_preview) {
            uint32_t *hdr = (uint32_t *)gray_pkt;
            hdr[0] = 0x49525056u; // 'IRPV'
            hdr[1] = OUT_W;
            hdr[2] = OUT_H;
            hdr[3] = ++g_preview_seq;
            int pfd = open("/tmp/cam_ir_preview.tmp", O_WRONLY | O_CREAT | O_TRUNC, 0644);
            if (pfd >= 0) {
                size_t total_sz = sizeof(gray_pkt);
                size_t off = 0;
                while (off < total_sz) {
                    ssize_t w = write(pfd, gray_pkt + off, total_sz - off);
                    if (w <= 0) break;
                    off += (size_t)w;
                }
                close(pfd);
                if (off == total_sz) {
                    chmod("/tmp/cam_ir_preview.tmp", 0644);
                    rename("/tmp/cam_ir_preview.tmp", "/tmp/cam_ir_preview.bin");
                    int afd = open("/tmp/cam_ir_preview_active", O_WRONLY | O_CREAT | O_TRUNC, 0644);
                    if (afd >= 0) close(afd);
                    chmod("/tmp/cam_ir_preview_active", 0644);
                }
            }
        }
        env->ReleaseShortArrayElements(outArr, dst, 0);
        ioctl(g_cap_fd, VIDIOC_QBUF, &buf);
        return JNI_TRUE;
    }

    if (g_fallback_open) {
        int fd = open("/tmp/face_frame.rgb565", O_RDONLY);
        if (fd < 0) return JNI_FALSE;
        uint32_t hdr[4] = {0};
        if (read(fd, hdr, 16) != 16 || hdr[0] != 640 || hdr[1] != 480) {
            close(fd);
            return JNI_FALSE;
        }
        jshort *dst = env->GetShortArrayElements(outArr, NULL);
        size_t need = OUT_W * OUT_H * 2;
        size_t got = 0;
        uint8_t *bp = (uint8_t *)dst;
        while (got < need) {
            ssize_t r = read(fd, bp + got, need - got);
            if (r <= 0) break;
            got += (size_t)r;
        }
        env->ReleaseShortArrayElements(outArr, dst, 0);
        close(fd);
        return (got == need) ? JNI_TRUE : JNI_FALSE;
    }
    return JNI_FALSE;
}

// ---------------- ONNX Runtime YuNet + SFace ----------------
static const OrtApi *g_ort = NULL;
static OrtEnv *g_env = NULL;
static OrtSession *g_yunet = NULL;
static OrtSession *g_sface = NULL;
static OrtMemoryInfo *g_mem = NULL;

static int init_ort() {
    if (g_yunet && g_sface) return 0;
    if (!g_ort) {
        void *h = dlopen("/postinstall/gbos/face/libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
        if (!h) h = dlopen("/data/local/tmp/libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
        if (!h) h = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
        if (!h) {
            LOGI("[FaceCamIR] dlopen libonnxruntime.so failed: %s", dlerror());
            return -1;
        }
        typedef const OrtApiBase* (*GetApiBaseFn)(void);
        auto get_base = (GetApiBaseFn)dlsym(h, "OrtGetApiBase");
        if (!get_base) return -1;
        g_ort = get_base()->GetApi(ORT_API_VERSION);
        if (!g_ort) return -1;
    }
    if (!g_env) {
        if (g_ort->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "FaceCamIR", &g_env) != NULL) return -1;
        if (g_ort->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &g_mem) != NULL) return -1;
    }
    OrtSessionOptions *opts = NULL;
    g_ort->CreateSessionOptions(&opts);
    g_ort->SetIntraOpNumThreads(opts, 4);
    g_ort->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL);

    if (!g_yunet) {
        const char *ynp = (access("/postinstall/gbos/face/yunet.onnx", R_OK) == 0) ? "/postinstall/gbos/face/yunet.onnx" : "/data/local/tmp/yunet.onnx";
        if (g_ort->CreateSession(g_env, ynp, opts, &g_yunet) != NULL) {
            g_ort->ReleaseSessionOptions(opts);
            return -1;
        }
    }
    if (!g_sface) {
        const char *sfp = (access("/postinstall/gbos/face/sface_int8.onnx", R_OK) == 0) ? "/postinstall/gbos/face/sface_int8.onnx" : "/data/local/tmp/sface_int8.onnx";
        if (g_ort->CreateSession(g_env, sfp, opts, &g_sface) != NULL) {
            g_ort->ReleaseSessionOptions(opts);
            return -1;
        }
    }
    g_ort->ReleaseSessionOptions(opts);
    LOGI("[FaceCamIR] ONNX Runtime YuNet + SFace initialized!");
    return 0;
}

// 2x2 SVD Umeyama similarity transform for 5 landmarks -> 112x112
static void svd_2x2(const double A[2][2], double U[2][2], double S[2], double Vt[2][2]) {
    // Compute U, S, Vt via Jacobi / polar decomposition
    double a = A[0][0], b = A[0][1], c = A[1][0], d = A[1][1];
    // Symmetrize A^T A
    double m00 = a*a + c*c;
    double m01 = a*b + c*d;
    double m11 = b*b + d*d;
    double theta = 0.5 * atan2(2.0 * m01, m00 - m11);
    double ct = cos(theta), st = sin(theta);
    // V = [[ct, -st], [st, ct]], so Vt = [[ct, st], [-st, ct]]
    double V[2][2] = {{ct, -st}, {st, ct}};
    double AV[2][2] = {
        {a*V[0][0] + b*V[1][0], a*V[0][1] + b*V[1][1]},
        {c*V[0][0] + d*V[1][0], c*V[0][1] + d*V[1][1]}
    };
    double s0 = hypot(AV[0][0], AV[1][0]);
    double s1 = hypot(AV[0][1], AV[1][1]);
    if (s0 < s1) {
        // swap columns so s0 >= s1
        double ts = s0; s0 = s1; s1 = ts;
        double tv0 = V[0][0], tv1 = V[1][0];
        V[0][0] = V[0][1]; V[1][0] = V[1][1];
        V[0][1] = tv0;     V[1][1] = tv1;
        AV[0][0] = a*V[0][0] + b*V[1][0]; AV[1][0] = c*V[0][0] + d*V[1][0];
        AV[0][1] = a*V[0][1] + b*V[1][1]; AV[1][1] = c*V[0][1] + d*V[1][1];
    }
    S[0] = s0; S[1] = s1;
    if (s0 > 1e-12) { U[0][0] = AV[0][0]/s0; U[1][0] = AV[1][0]/s0; }
    else { U[0][0] = 1.0; U[1][0] = 0.0; }
    if (s1 > 1e-12) { U[0][1] = AV[0][1]/s1; U[1][1] = AV[1][1]/s1; }
    else { U[0][1] = -U[1][0]; U[1][1] = U[0][0]; }
    Vt[0][0] = V[0][0]; Vt[0][1] = V[1][0];
    Vt[1][0] = V[0][1]; Vt[1][1] = V[1][1];
}

static void compute_similarity_2x3(const float src[5][2], double M[2][3]) {
    const float dst[5][2] = {
        {38.2946f, 51.6963f}, {73.5318f, 51.5014f},
        {56.0252f, 71.7366f}, {41.5493f, 92.3655f}, {70.7299f, 92.2041f}
    };
    double src_m[2] = {0, 0}, dst_m[2] = {56.0262, 71.9008};
    for (int i = 0; i < 5; i++) { src_m[0] += src[i][0]; src_m[1] += src[i][1]; }
    src_m[0] /= 5.0; src_m[1] /= 5.0;

    double sd[5][2], dd[5][2], A[2][2] = {{0,0},{0,0}};
    double var_sum = 0.0;
    for (int i = 0; i < 5; i++) {
        sd[i][0] = src[i][0] - src_m[0];
        sd[i][1] = src[i][1] - src_m[1];
        dd[i][0] = dst[i][0] - dst_m[0];
        dd[i][1] = dst[i][1] - dst_m[1];
        var_sum += sd[i][0]*sd[i][0] + sd[i][1]*sd[i][1];
        A[0][0] += dd[i][0]*sd[i][0]; A[0][1] += dd[i][0]*sd[i][1];
        A[1][0] += dd[i][1]*sd[i][0]; A[1][1] += dd[i][1]*sd[i][1];
    }
    for (int r=0;r<2;r++) for (int c=0;c<2;c++) A[r][c] /= 5.0;
    var_sum /= 5.0;

    double U[2][2], S[2], Vt[2][2];
    svd_2x2(A, U, S, Vt);
    double detA = A[0][0]*A[1][1] - A[0][1]*A[1][0];
    double d[2] = {1.0, (detA < 0.0) ? -1.0 : 1.0};
    double detU = U[0][0]*U[1][1] - U[0][1]*U[1][0];
    double detVt = Vt[0][0]*Vt[1][1] - Vt[0][1]*Vt[1][0];
    if (S[1] <= S[0] * 1e-6 && (detU * detVt) < 0.0) d[1] = -1.0;

    double T[2][2] = {
        {U[0][0]*d[0]*Vt[0][0] + U[0][1]*d[1]*Vt[1][0], U[0][0]*d[0]*Vt[0][1] + U[0][1]*d[1]*Vt[1][1]},
        {U[1][0]*d[0]*Vt[0][0] + U[1][1]*d[1]*Vt[1][0], U[1][0]*d[0]*Vt[0][1] + U[1][1]*d[1]*Vt[1][1]}
    };
    double scale = (var_sum > 1e-12) ? ((S[0]*d[0] + S[1]*d[1]) / var_sum) : 1.0;
    double tx = dst_m[0] - scale * (T[0][0]*src_m[0] + T[0][1]*src_m[1]);
    double ty = dst_m[1] - scale * (T[1][0]*src_m[0] + T[1][1]*src_m[1]);
    M[0][0] = scale * T[0][0]; M[0][1] = scale * T[0][1]; M[0][2] = tx;
    M[1][0] = scale * T[1][0]; M[1][1] = scale * T[1][1]; M[1][2] = ty;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_gbos_face_FaceCam_hasEmbeddingModel(JNIEnv *, jclass) {
    return (init_ort() == 0) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_gbos_face_FaceCam_extractEmbedding(JNIEnv *env, jclass, jshortArray rgb565Arr, jfloatArray boxOut) {
    if (!rgb565Arr || env->GetArrayLength(rgb565Arr) < OUT_W * OUT_H) return NULL;
    if (init_ort() != 0) return NULL;

    jshort *pix = env->GetShortArrayElements(rgb565Arr, NULL);
    // Prepare YuNet input [1, 3, 640, 640] NCHW BGR float32 in [0..255]
    const int YN = 640;
    float *yn_in = (float *)calloc(3 * YN * YN, sizeof(float));
    uint8_t *img_rgb = (uint8_t *)malloc(OUT_W * OUT_H * 3);
    for (int y = 0; y < OUT_H; y++) {
        for (int x = 0; x < OUT_W; x++) {
            uint16_t p = (uint16_t)pix[y * OUT_W + x];
            uint8_t r = ((p >> 11) & 0x1f) << 3;
            uint8_t g = ((p >> 5) & 0x3f) << 2;
            uint8_t b = (p & 0x1f) << 3;
            img_rgb[(y * OUT_W + x) * 3 + 0] = r;
            img_rgb[(y * OUT_W + x) * 3 + 1] = g;
            img_rgb[(y * OUT_W + x) * 3 + 2] = b;
            yn_in[0 * YN * YN + y * YN + x] = (float)b;
            yn_in[1 * YN * YN + y * YN + x] = (float)g;
            yn_in[2 * YN * YN + y * YN + x] = (float)r;
        }
    }
    env->ReleaseShortArrayElements(rgb565Arr, pix, JNI_ABORT);

    int64_t yn_dims[4] = {1, 3, YN, YN};
    OrtValue *yn_tensor = NULL;
    g_ort->CreateTensorWithDataAsOrtValue(g_mem, yn_in, 3 * YN * YN * sizeof(float),
                                           yn_dims, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &yn_tensor);
    const char *yn_in_names[1] = {"input"};
    const char *yn_out_names[12] = {
        "cls_8","cls_16","cls_32","obj_8","obj_16","obj_32",
        "bbox_8","bbox_16","bbox_32","kps_8","kps_16","kps_32"
    };
    OrtValue *yn_outs[12] = {0};
    OrtStatus *st = g_ort->Run(g_yunet, NULL, yn_in_names, &yn_tensor, 1, yn_out_names, 12, yn_outs);
    g_ort->ReleaseValue(yn_tensor);
    free(yn_in);
    if (st != NULL) {
        g_ort->ReleaseStatus(st);
        free(img_rgb);
        return NULL;
    }

    float best_score = 0.0f;
    float best_box[4] = {0};
    float best_kps[5][2] = {{0}};
    const int strides[3] = {8, 16, 32};
    for (int s = 0; s < 3; s++) {
        int cols = YN / strides[s];
        int rows = YN / strides[s];
        float *cls_v = NULL, *obj_v = NULL, *bbox_v = NULL, *kps_v = NULL;
        g_ort->GetTensorMutableData(yn_outs[s], (void **)&cls_v);
        g_ort->GetTensorMutableData(yn_outs[s + 3], (void **)&obj_v);
        g_ort->GetTensorMutableData(yn_outs[s + 6], (void **)&bbox_v);
        g_ort->GetTensorMutableData(yn_outs[s + 9], (void **)&kps_v);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                int idx = r * cols + c;
                float cs = cls_v[idx]; if (cs < 0.f) cs = 0.f; else if (cs > 1.f) cs = 1.f;
                float os = obj_v[idx]; if (os < 0.f) os = 0.f; else if (os > 1.f) os = 1.f;
                float sc = sqrtf(cs * os);
                if (sc > best_score) {
                    float cx = (c + bbox_v[idx * 4 + 0]) * strides[s];
                    float cy = (r + bbox_v[idx * 4 + 1]) * strides[s];
                    float w  = expf(bbox_v[idx * 4 + 2]) * strides[s];
                    float h  = expf(bbox_v[idx * 4 + 3]) * strides[s];
                    if (w < 40.f || h < 40.f) continue;
                    best_score = sc;
                    best_box[0] = cx - w * 0.5f;
                    best_box[1] = cy - h * 0.5f;
                    best_box[2] = w;
                    best_box[3] = h;
                    for (int n = 0; n < 5; n++) {
                        best_kps[n][0] = (kps_v[idx * 10 + 2 * n] + c) * strides[s];
                        best_kps[n][1] = (kps_v[idx * 10 + 2 * n + 1] + r) * strides[s];
                    }
                }
            }
        }
    }
    for (int i = 0; i < 12; i++) if (yn_outs[i]) g_ort->ReleaseValue(yn_outs[i]);

    if (boxOut && env->GetArrayLength(boxOut) >= 5) {
        float tmp[5] = {best_box[0], best_box[1], best_box[2], best_box[3], best_score};
        env->SetFloatArrayRegion(boxOut, 0, 5, tmp);
    }
    if (best_score < 0.55f) {
        free(img_rgb);
        return NULL;
    }

    // Align 112x112 via inverse affine warp
    double M[2][3];
    compute_similarity_2x3(best_kps, M);
    double det = M[0][0] * M[1][1] - M[0][1] * M[1][0];
    if (fabs(det) < 1e-9) { free(img_rgb); return NULL; }
    double inv[2][3] = {
        { M[1][1]/det, -M[0][1]/det, (M[0][1]*M[1][2] - M[1][1]*M[0][2])/det },
        {-M[1][0]/det,  M[0][0]/det, (M[1][0]*M[0][2] - M[0][0]*M[1][2])/det }
    };

    const int SF = 112;
    float *sf_in = (float *)malloc(3 * SF * SF * sizeof(float));
    for (int dy = 0; dy < SF; dy++) {
        for (int dx = 0; dx < SF; dx++) {
            double sx = inv[0][0] * dx + inv[0][1] * dy + inv[0][2];
            double sy = inv[1][0] * dx + inv[1][1] * dy + inv[1][2];
            int x0 = (int)floor(sx), y0 = (int)floor(sy);
            double fx = sx - x0, fy = sy - y0;
            for (int ch = 0; ch < 3; ch++) {
                float val = 0.0f;
                if (x0 >= 0 && x0 + 1 < OUT_W && y0 >= 0 && y0 + 1 < OUT_H) {
                    float v00 = img_rgb[(y0 * OUT_W + x0) * 3 + ch];
                    float v10 = img_rgb[(y0 * OUT_W + x0 + 1) * 3 + ch];
                    float v01 = img_rgb[((y0 + 1) * OUT_W + x0) * 3 + ch];
                    float v11 = img_rgb[((y0 + 1) * OUT_W + x0 + 1) * 3 + ch];
                    val = (float)((1-fx)*(1-fy)*v00 + fx*(1-fy)*v10 + (1-fx)*fy*v01 + fx*fy*v11);
                }
                sf_in[ch * SF * SF + dy * SF + dx] = val;
            }
        }
    }
    free(img_rgb);

    int64_t sf_dims[4] = {1, 3, SF, SF};
    OrtValue *sf_tensor = NULL;
    g_ort->CreateTensorWithDataAsOrtValue(g_mem, sf_in, 3 * SF * SF * sizeof(float),
                                           sf_dims, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &sf_tensor);
    const char *sf_in_names[1] = {"data"};
    const char *sf_out_names[1] = {"fc1"};
    OrtValue *sf_out = NULL;
    st = g_ort->Run(g_sface, NULL, sf_in_names, &sf_tensor, 1, sf_out_names, 1, &sf_out);
    g_ort->ReleaseValue(sf_tensor);
    free(sf_in);
    if (st != NULL) {
        g_ort->ReleaseStatus(st);
        return NULL;
    }

    float *feat = NULL;
    g_ort->GetTensorMutableData(sf_out, (void **)&feat);
    float norm2 = 0.0f;
    for (int i = 0; i < 128; i++) norm2 += feat[i] * feat[i];
    norm2 = sqrtf(norm2);
    float norm_feat[128];
    for (int i = 0; i < 128; i++) norm_feat[i] = (norm2 > 1e-12f) ? (feat[i] / norm2) : 0.0f;
    g_ort->ReleaseValue(sf_out);

    jfloatArray out = env->NewFloatArray(128);
    if (out) env->SetFloatArrayRegion(out, 0, 128, norm_feat);
    return out;
}
