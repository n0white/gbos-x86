package com.gbos.face;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.media.FaceDetector;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.view.Surface;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Userspace Face Unlock service for gbOS86 on Surface Laptop 7.
 * Implements all Android 17 IFaceService (1..34) and IBiometricAuthenticator (1..12)
 * transactions so SystemUI and Settings never hit RemoteException.rethrowFromSystemServer().
 */
public final class FaceDaemon {
    private static final String TEMPLATE_DIR = "/data/system/gbos_face_templates";
    private static final String LEGACY_TEMPLATE_DIR = "/data/adb/modules/gbos_surface_touchpad_fix/face_templates";
    private static final String VIDEO_DEV = "/dev/video42";
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;
    private static final int SENSOR_ID = 0;

    private static final String IFACE_DESC = "android.hardware.face.IFaceService";
    private static final String IBIO_AUTH_DESC = "android.hardware.biometrics.IBiometricAuthenticator";
    private static final String IFACE_RECV_DESC = "android.hardware.face.IFaceServiceReceiver";
    private static final String IBIO_RECV_DESC = "android.hardware.biometrics.IBiometricSensorReceiver";
    private static final String IAUTH_REG_CB_DESC = "android.hardware.face.IFaceAuthenticatorsRegisteredCallback";

    // IFaceService transactions (Android 17)
    private static final int TX_CREATE_TEST_SESSION = 1;
    private static final int TX_DUMP_PROTO = 2;
    private static final int TX_GET_SENSOR_PROPS_INTERNAL = 3;
    private static final int TX_GET_SENSOR_PROPS = 4;
    private static final int TX_AUTHENTICATE = 5;
    private static final int TX_DETECT_FACE = 6;
    private static final int TX_PREPARE_FOR_AUTH = 7;
    private static final int TX_START_PREPARED_CLIENT = 8;
    private static final int TX_CANCEL_AUTH = 9;
    private static final int TX_CANCEL_FACE_DETECT = 10;
    private static final int TX_CANCEL_AUTH_FROM_SVC = 11;
    private static final int TX_ENROLL = 12;
    private static final int TX_ENROLL_REMOTELY = 13;
    private static final int TX_CANCEL_ENROLL = 14;
    private static final int TX_REMOVE = 15;
    private static final int TX_REMOVE_ALL = 16;
    private static final int TX_GET_ENROLLED_FACES = 17;
    private static final int TX_IS_HW_DETECTED = 18;
    private static final int TX_GENERATE_CHALLENGE = 19;
    private static final int TX_REVOKE_CHALLENGE = 20;
    private static final int TX_HAS_ENROLLED_FACES = 21;
    private static final int TX_GET_LOCKOUT_MODE = 22;
    private static final int TX_INVALIDATE_AUTH_ID = 23;
    private static final int TX_GET_AUTH_ID = 24;
    private static final int TX_RESET_LOCKOUT = 25;
    private static final int TX_ADD_LOCKOUT_RESET_CB = 26;
    private static final int TX_SET_FEATURE = 27;
    private static final int TX_GET_FEATURE = 28;
    private static final int TX_REGISTER_AUTHENTICATORS = 29;
    private static final int TX_ADD_AUTH_REG_CB = 30;
    private static final int TX_REG_AUTH_STATE_LISTENER = 31;
    private static final int TX_UNREG_AUTH_STATE_LISTENER = 32;
    private static final int TX_REG_BIO_STATE_LISTENER = 33;
    private static final int TX_SCHEDULE_WATCHDOG = 34;

    // IBiometricAuthenticator transactions
    private static final int BIO_CREATE_TEST_SESSION = 1;
    private static final int BIO_GET_SENSOR_PROPS = 2;
    private static final int BIO_DUMP_PROTO = 3;
    private static final int BIO_PREPARE_FOR_AUTH = 4;
    private static final int BIO_START_PREPARED_CLIENT = 5;
    private static final int BIO_CANCEL_AUTH_FROM_SVC = 6;
    private static final int BIO_IS_HW_DETECTED = 7;
    private static final int BIO_HAS_ENROLLED = 8;
    private static final int BIO_GET_LOCKOUT_MODE = 9;
    private static final int BIO_INVALIDATE_AUTH_ID = 10;
    private static final int BIO_GET_AUTH_ID = 11;
    private static final int BIO_RESET_LOCKOUT = 12;

    // IFaceServiceReceiver transactions
    private static final int RECV_ON_ENROLL_RESULT = 1;
    private static final int RECV_ON_ACQUIRED = 2;
    private static final int RECV_ON_AUTH_SUCCEEDED = 3;
    private static final int RECV_ON_FACE_DETECTED = 4;
    private static final int RECV_ON_AUTH_FAILED = 5;
    private static final int RECV_ON_ERROR = 6;
    private static final int RECV_ON_REMOVED = 7;
    private static final int RECV_ON_FEATURE_SET = 8;
    private static final int RECV_ON_FEATURE_GET = 9;
    private static final int RECV_ON_CHALLENGE_GENERATED = 10;

    // IBiometricSensorReceiver transactions
    private static final int BRECV_ON_AUTH_SUCCEEDED = 1;
    private static final int BRECV_ON_AUTH_FAILED = 2;
    private static final int BRECV_ON_ERROR = 3;
    private static final int BRECV_ON_ACQUIRED = 4;

    // IBiometricStateListener transactions
    private static final String IBIO_STATE_LISTENER_DESC = "android.hardware.biometrics.IBiometricStateListener";
    private static final int BIO_STATE_ON_ENROLLMENTS_CHANGED = 3;

    private static final java.util.concurrent.CopyOnWriteArrayList<IBinder> sBioStateListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private static final AtomicLong sReqIds = new AtomicLong(1);
    private static final Object sCamLock = new Object();
    private static volatile AtomicBoolean sActiveCancel = null;
    private static volatile IBinder sActiveRecv = null;
    private static volatile boolean sActiveIsBioRecv = false;
    private static volatile int sActiveBioCookie = 0;
    private static volatile IBinder sBioServiceBinder = null;

    private static Parcelable sSensorProps;
    private static Constructor<?> sFaceCtor;

    private static final Map<Integer, PendingBioAuth> sPendingBio = new ConcurrentHashMap<>();
    private static final Map<Integer, PendingFaceAuth> sPendingFace = new ConcurrentHashMap<>();

    private static final class PendingBioAuth {
        final int userId;
        final IBinder recv;
        final int cookie;
        PendingBioAuth(int u, IBinder r, int c) { userId = u; recv = r; cookie = c; }
    }

    private static final class PendingFaceAuth {
        final int userId;
        final IBinder recv;
        PendingFaceAuth(int u, IBinder r) { userId = u; recv = r; }
    }

    public static void main(String[] args) {
        if (args != null && args.length > 0 && "--test-cam".equals(args[0])) {
            runCamSelfTest();
            return;
        }
        System.out.println("[FaceDaemon] Initializing GbosFaceDaemon...");
        new File(TEMPLATE_DIR).mkdirs();
        initReflection();

        Binder faceService = new FaceServiceBinder();
        Binder bioAuth = new BiometricAuthBinder();

        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method addService = sm.getMethod("addService", String.class, IBinder.class);
            addService.invoke(null, "face", faceService);
            System.out.println("[FaceDaemon] Registered successfully to ServiceManager as 'face'!");
        } catch (Throwable t) {
            System.out.println("[FaceDaemon] Failed to addService 'face': " + t);
            t.printStackTrace();
        }

        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            IBinder bioBinder = (IBinder) getService.invoke(null, "biometric");
            if (bioBinder != null) {
                sBioServiceBinder = bioBinder;
                Class<?> bioStub = Class.forName("android.hardware.biometrics.IBiometricService$Stub");
                Object bioSvc = bioStub.getMethod("asInterface", IBinder.class).invoke(null, bioBinder);
                Class<?> authIf = Class.forName("android.hardware.biometrics.IBiometricAuthenticator");
                Class<?> authStub = Class.forName("android.hardware.biometrics.IBiometricAuthenticator$Stub");
                Object authProxy = authStub.getMethod("asInterface", IBinder.class).invoke(null, bioAuth);
                Class<?> bioClass = Class.forName("android.hardware.biometrics.IBiometricService");
                // registerAuthenticator(int id, int modality, int strength, IBiometricAuthenticator)
                // modality 8 = TYPE_FACE, strength 255 = BIOMETRIC_WEAK
                Method reg = bioClass.getMethod("registerAuthenticator", int.class, int.class, int.class, authIf);
                reg.invoke(bioSvc, SENSOR_ID, 8, 255, authProxy);
                System.out.println("[FaceDaemon] Registered to BiometricService successfully!");
            } else {
                System.out.println("[FaceDaemon] Warning: biometric service binder is null");
            }
        } catch (Throwable t) {
            System.out.println("[FaceDaemon] Warning: BiometricService registration: " + t.getMessage());
            t.printStackTrace();
        }

        System.out.println("[FaceDaemon] Daemon loop active and listening for events.");
        while (true) {
            try {
                Thread.sleep(60000);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private static void initReflection() {
        try {
            Class<?> spCls = Class.forName("android.hardware.face.FaceSensorPropertiesInternal");
            Constructor<?> ctor = spCls.getConstructor(
                    int.class, int.class, int.class, List.class,
                    int.class, boolean.class, boolean.class, boolean.class);
            // id=0, strength=1 (WEAK), maxEnroll=1, componentInfo=empty, faceType=1 (RGB), detect=true, selfIllum=false, resetHat=false
            sSensorProps = (Parcelable) ctor.newInstance(
                    SENSOR_ID, 1, 1, Collections.emptyList(), 1, true, false, false);
            System.out.println("[FaceDaemon] Sensor properties initialized: " + sSensorProps);
        } catch (Throwable t) {
            System.out.println("[FaceDaemon] Error initializing sensor properties: " + t);
            t.printStackTrace();
        }
        try {
            Class<?> fCls = Class.forName("android.hardware.face.Face");
            sFaceCtor = fCls.getConstructor(CharSequence.class, int.class, long.class);
        } catch (Throwable t) {
            System.out.println("[FaceDaemon] Error initializing Face constructor: " + t);
        }
    }

    private static Parcelable createFaceObject(int userId) {
        try {
            if (sFaceCtor != null) {
                return (Parcelable) sFaceCtor.newInstance("Face 1", 1, (long) userId + 1000L);
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
        return null;
    }

    private static File getTemplateFile(int userId) {
        File cur = new File(TEMPLATE_DIR, "user_" + userId + ".dat");
        if (!cur.exists()) {
            File leg = new File(LEGACY_TEMPLATE_DIR, "user_" + userId + ".dat");
            if (leg.exists() && leg.length() > 4) {
                try {
                    new File(TEMPLATE_DIR).mkdirs();
                    java.nio.file.Files.copy(leg.toPath(), cur.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (Throwable ignored) {}
            }
        }
        return cur;
    }

    private static boolean isUserEnrolled(int userId) {
        File f = getTemplateFile(userId);
        return f.exists() && f.length() > 4;
    }

    private static void cancelCurrentWorker(int errorCode) {
        AtomicBoolean c = sActiveCancel;
        if (c != null) c.set(true);
        IBinder r = sActiveRecv;
        boolean isBio = sActiveIsBioRecv;
        int cookie = sActiveBioCookie;
        sActiveRecv = null;
        if (r != null && errorCode > 0) {
            if (isBio) sendBioError(r, cookie, errorCode, 0);
            else sendFaceError(r, errorCode, 0);
        }
    }

    private static int readUserIdFromOptions(Parcel data) {
        int userId = 10;
        try {
            if (data.readInt() != 0) {
                Class<?> optCls = Class.forName("android.hardware.face.FaceAuthenticateOptions");
                @SuppressWarnings("unchecked")
                Parcelable.Creator<?> creator = (Parcelable.Creator<?>) optCls.getField("CREATOR").get(null);
                Object opts = creator.createFromParcel(data);
                if (opts != null) {
                    userId = (Integer) optCls.getMethod("getUserId").invoke(opts);
                }
            }
        } catch (Throwable t) {
            System.out.println("[FaceDaemon] Could not read userId from options, using 10: " + t);
        }
        return userId;
    }

    private static final class FaceServiceBinder extends Binder {
        @Override
        public String getInterfaceDescriptor() {
            return IFACE_DESC;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            switch (code) {
                case INTERFACE_TRANSACTION: {
                    if (reply != null) reply.writeString(IFACE_DESC);
                    return true;
                }
                case TX_CREATE_TEST_SESSION: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeStrongBinder(null);
                    }
                    return true;
                }
                case TX_DUMP_PROTO: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeByteArray(new byte[0]);
                    }
                    return true;
                }
                case TX_GET_SENSOR_PROPS_INTERNAL: {
                    data.enforceInterface(IFACE_DESC);
                    data.readString();
                    if (reply != null) {
                        reply.writeNoException();
                        List<Parcelable> list = new ArrayList<>();
                        if (sSensorProps != null) list.add(sSensorProps);
                        reply.writeTypedList(list);
                    }
                    return true;
                }
                case TX_GET_SENSOR_PROPS: {
                    data.enforceInterface(IFACE_DESC);
                    data.readInt();
                    data.readString();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeTypedObject(sSensorProps, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    }
                    return true;
                }
                case TX_AUTHENTICATE: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder();
                    data.readLong();
                    final IBinder recv = data.readStrongBinder();
                    final int userId = readUserIdFromOptions(data);
                    long reqId = sReqIds.getAndIncrement();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(reqId);
                    }
                    System.out.println("[FaceDaemon] authenticate requested for user " + userId);
                    startFaceAuthWorker(userId, recv);
                    return true;
                }
                case TX_DETECT_FACE: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder();
                    final IBinder recv = data.readStrongBinder();
                    final int userId = readUserIdFromOptions(data);
                    long reqId = sReqIds.getAndIncrement();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(reqId);
                    }
                    startFaceDetectWorker(userId, recv);
                    return true;
                }
                case TX_PREPARE_FOR_AUTH: {
                    data.enforceInterface(IFACE_DESC);
                    data.readBoolean();
                    data.readStrongBinder();
                    data.readLong();
                    IBinder recv = data.readStrongBinder();
                    int userId = readUserIdFromOptions(data);
                    long requestId = data.readLong();
                    int cookie = data.readInt();
                    if (recv != null) sPendingFace.put(cookie, new PendingFaceAuth(userId, recv));
                    if (reply != null) reply.writeNoException();
                    new Thread(() -> notifyReadyForAuthentication(requestId, cookie), "FaceReady-" + cookie).start();
                    return true;
                }
                case TX_START_PREPARED_CLIENT: {
                    data.enforceInterface(IFACE_DESC);
                    data.readInt(); // sensorId
                    int cookie = data.readInt();
                    if (reply != null) reply.writeNoException();
                    PendingFaceAuth p = sPendingFace.remove(cookie);
                    if (p != null) startFaceAuthWorker(p.userId, p.recv);
                    return true;
                }
                case TX_CANCEL_AUTH:
                case TX_CANCEL_FACE_DETECT:
                case TX_CANCEL_AUTH_FROM_SVC: {
                    data.enforceInterface(IFACE_DESC);
                    System.out.println("[FaceDaemon] cancelAuthentication called (tx=" + code + ")");
                    cancelCurrentWorker(5); // FACE_ERROR_CANCELED
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case TX_ENROLL: {
                    data.enforceInterface(IFACE_DESC);
                    final int userId = data.readInt();
                    data.readStrongBinder(); // token
                    data.createByteArray(); // hat
                    final IBinder recv = data.readStrongBinder();
                    data.readString(); // opPkg
                    data.createIntArray(); // disabledFeatures
                    Surface surf = null;
                    if (data.readInt() != 0) {
                        surf = Surface.CREATOR.createFromParcel(data);
                    }
                    final Surface previewSurface = surf;
                    long reqId = sReqIds.getAndIncrement();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(reqId);
                    }
                    System.out.println("[FaceDaemon] enroll requested for user " + userId + ", previewSurface=" + previewSurface);
                    startEnrollWorker(userId, recv, previewSurface);
                    return true;
                }
                case TX_ENROLL_REMOTELY: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(0L);
                    }
                    return true;
                }
                case TX_CANCEL_ENROLL: {
                    data.enforceInterface(IFACE_DESC);
                    System.out.println("[FaceDaemon] cancelEnrollment called");
                    cancelCurrentWorker(5);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case TX_REMOVE: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder();
                    int faceId = data.readInt();
                    int userId = data.readInt();
                    IBinder recv = data.readStrongBinder();
                    data.readString();
                    System.out.println("[FaceDaemon] remove face templates requested (faceId=" + faceId + ", user=" + userId + ")");
                    File tf = getTemplateFile(userId);
                    if (tf.exists()) tf.delete();
                    if (reply != null) reply.writeNoException();
                    sendFaceRemoved(recv, createFaceObject(userId));
                    notifyAllBioStateListeners(userId, false);
                    return true;
                }
                case TX_REMOVE_ALL: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder();
                    int userId = data.readInt();
                    IBinder recv = data.readStrongBinder();
                    data.readString();
                    System.out.println("[FaceDaemon] removeAll face templates requested (user=" + userId + ")");
                    File tf = getTemplateFile(userId);
                    if (tf.exists()) tf.delete();
                    if (reply != null) reply.writeNoException();
                    sendFaceRemoved(recv, createFaceObject(userId));
                    notifyAllBioStateListeners(userId, false);
                    return true;
                }
                case TX_GET_ENROLLED_FACES: {
                    data.enforceInterface(IFACE_DESC);
                    data.readInt();
                    int userId = data.readInt();
                    data.readString();
                    List<Parcelable> list = new ArrayList<>();
                    if (isUserEnrolled(userId)) {
                        Parcelable f = createFaceObject(userId);
                        if (f != null) list.add(f);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeTypedList(list);
                    }
                    return true;
                }
                case TX_IS_HW_DETECTED: {
                    data.enforceInterface(IFACE_DESC);
                    data.readInt();
                    data.readString();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeBoolean(true);
                    }
                    return true;
                }
                case TX_GENERATE_CHALLENGE: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder();
                    int sensorId = data.readInt();
                    int userId = data.readInt();
                    IBinder recv = data.readStrongBinder();
                    data.readString();
                    long challenge = System.currentTimeMillis();
                    System.out.println("[FaceDaemon] generateChallenge(user=" + userId + ") -> " + challenge);
                    if (reply != null) reply.writeNoException();
                    sendChallengeGenerated(recv, sensorId, userId, challenge);
                    return true;
                }
                case TX_REVOKE_CHALLENGE: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case TX_HAS_ENROLLED_FACES: {
                    data.enforceInterface(IFACE_DESC);
                    data.readInt();
                    int userId = data.readInt();
                    data.readString();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeBoolean(isUserEnrolled(userId));
                    }
                    return true;
                }
                case TX_GET_LOCKOUT_MODE: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(0); // LOCKOUT_NONE
                    }
                    return true;
                }
                case TX_INVALIDATE_AUTH_ID: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case TX_GET_AUTH_ID: {
                    data.enforceInterface(IFACE_DESC);
                    data.readInt();
                    int userId = data.readInt();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(isUserEnrolled(userId) ? 123456789L : 0L);
                    }
                    return true;
                }
                case TX_RESET_LOCKOUT:
                case TX_ADD_LOCKOUT_RESET_CB:
                case TX_REGISTER_AUTHENTICATORS:
                case TX_REG_AUTH_STATE_LISTENER:
                case TX_UNREG_AUTH_STATE_LISTENER: {
                    data.enforceInterface(IFACE_DESC);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case TX_REG_BIO_STATE_LISTENER: {
                    data.enforceInterface(IFACE_DESC);
                    IBinder listener = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    if (listener != null) {
                        sBioStateListeners.addIfAbsent(listener);
                        notifyExistingEnrollments(listener);
                    }
                    return true;
                }
                case TX_SET_FEATURE: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder(); // token
                    data.readInt(); // userId
                    int feature = data.readInt();
                    data.readBoolean(); // enabled
                    data.createByteArray(); // hat
                    IBinder recv = data.readStrongBinder();
                    data.readString(); // opPkg
                    if (reply != null) reply.writeNoException();
                    sendFeatureSet(recv, true, feature);
                    return true;
                }
                case TX_GET_FEATURE: {
                    data.enforceInterface(IFACE_DESC);
                    data.readStrongBinder(); // token
                    data.readInt(); // userId
                    int feature = data.readInt();
                    IBinder recv = data.readStrongBinder();
                    data.readString(); // opPkg
                    if (reply != null) reply.writeNoException();
                    sendFeatureGet(recv, true, new int[]{feature}, new boolean[]{false});
                    return true;
                }
                case TX_ADD_AUTH_REG_CB: {
                    data.enforceInterface(IFACE_DESC);
                    IBinder cb = data.readStrongBinder();
                    if (reply != null) reply.writeNoException();
                    if (cb != null) {
                        Parcel p = Parcel.obtain();
                        try {
                            p.writeInterfaceToken(IAUTH_REG_CB_DESC);
                            List<Parcelable> list = new ArrayList<>();
                            if (sSensorProps != null) list.add(sSensorProps);
                            p.writeTypedList(list);
                            cb.transact(1, p, null, IBinder.FLAG_ONEWAY);
                        } catch (Throwable t) {
                            t.printStackTrace();
                        } finally {
                            p.recycle();
                        }
                    }
                    return true;
                }
                case TX_SCHEDULE_WATCHDOG: {
                    data.enforceInterface(IFACE_DESC);
                    // oneway void scheduleWatchdog()
                    return true;
                }
                case DUMP_TRANSACTION: {
                    return true;
                }
                default:
                    System.out.println("[FaceDaemon] Unhandled IFaceService tx=" + code);
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }

    private static final class BiometricAuthBinder extends Binder {
        @Override
        public String getInterfaceDescriptor() {
            return IBIO_AUTH_DESC;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            switch (code) {
                case INTERFACE_TRANSACTION: {
                    if (reply != null) reply.writeString(IBIO_AUTH_DESC);
                    return true;
                }
                case BIO_CREATE_TEST_SESSION: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeStrongBinder(null);
                    }
                    return true;
                }
                case BIO_GET_SENSOR_PROPS: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    data.readString();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeTypedObject(sSensorProps, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    }
                    return true;
                }
                case BIO_DUMP_PROTO: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeByteArray(new byte[0]);
                    }
                    return true;
                }
                case BIO_PREPARE_FOR_AUTH: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    data.readBoolean(); // requireConfirmation
                    data.readStrongBinder(); // token
                    data.readLong(); // opId
                    int userId = data.readInt();
                    IBinder recv = data.readStrongBinder();
                    data.readString(); // opPkg
                    long requestId = data.readLong(); // requestId
                    int cookie = data.readInt();
                    if (recv != null) sPendingBio.put(cookie, new PendingBioAuth(userId, recv, cookie));
                    if (reply != null) reply.writeNoException();
                    new Thread(() -> notifyReadyForAuthentication(requestId, cookie), "BioReady-" + cookie).start();
                    return true;
                }
                case BIO_START_PREPARED_CLIENT: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    int cookie = data.readInt();
                    if (reply != null) reply.writeNoException();
                    PendingBioAuth p = sPendingBio.remove(cookie);
                    if (p != null) startBioAuthWorker(p.userId, p.recv, p.cookie);
                    return true;
                }
                case BIO_CANCEL_AUTH_FROM_SVC: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    cancelCurrentWorker(5);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case BIO_IS_HW_DETECTED: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeBoolean(true);
                    }
                    return true;
                }
                case BIO_HAS_ENROLLED: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    int userId = data.readInt();
                    data.readString();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeBoolean(isUserEnrolled(userId));
                    }
                    return true;
                }
                case BIO_GET_LOCKOUT_MODE: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(0);
                    }
                    return true;
                }
                case BIO_INVALIDATE_AUTH_ID:
                case BIO_RESET_LOCKOUT: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                case BIO_GET_AUTH_ID: {
                    data.enforceInterface(IBIO_AUTH_DESC);
                    int userId = data.readInt();
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(isUserEnrolled(userId) ? 123456789L : 0L);
                    }
                    return true;
                }
                default:
                    System.out.println("[FaceDaemon] Unhandled IBiometricAuthenticator tx=" + code);
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }

    private static void startEnrollWorker(final int userId, final IBinder recv, final Surface previewSurface) {
        cancelCurrentWorker(0);
        final AtomicBoolean cancel = new AtomicBoolean(false);
        sActiveCancel = cancel;
        sActiveRecv = recv;
        sActiveIsBioRecv = false;
        Thread t = new Thread(() -> handleEnrollment(userId, recv, previewSurface, cancel), "FaceEnrollWorker");
        t.start();
    }

    private static void startFaceAuthWorker(final int userId, final IBinder recv) {
        cancelCurrentWorker(0);
        final AtomicBoolean cancel = new AtomicBoolean(false);
        sActiveCancel = cancel;
        sActiveRecv = recv;
        sActiveIsBioRecv = false;
        Thread t = new Thread(() -> handleAuthentication(userId, recv, false, cancel), "FaceAuthWorker");
        t.start();
    }

    private static void startFaceDetectWorker(final int userId, final IBinder recv) {
        cancelCurrentWorker(0);
        final AtomicBoolean cancel = new AtomicBoolean(false);
        sActiveCancel = cancel;
        sActiveRecv = recv;
        sActiveIsBioRecv = false;
        Thread t = new Thread(() -> {
            if (!isUserEnrolled(userId)) {
                sendFaceError(recv, 11, 0);
                return;
            }
            sendFaceDetected(recv, SENSOR_ID, userId, false);
        }, "FaceDetectWorker");
        t.start();
    }

    private static void startBioAuthWorker(final int userId, final IBinder recv, final int cookie) {
        cancelCurrentWorker(0);
        final AtomicBoolean cancel = new AtomicBoolean(false);
        sActiveCancel = cancel;
        sActiveRecv = recv;
        sActiveIsBioRecv = true;
        sActiveBioCookie = cookie;
        Thread t = new Thread(() -> handleAuthentication(userId, recv, true, cancel), "BioFaceAuthWorker");
        t.start();
    }

    private static void handleEnrollment(int userId, IBinder recv, Surface previewSurface, AtomicBoolean cancel) {
        System.out.println("[FaceEnroll] Starting enrollment for user " + userId);
        synchronized (sCamLock) {
            FaceCam.setEnrollPreview(true);
            if (!FaceCam.openCamera(VIDEO_DEV)) {
                FaceCam.setEnrollPreview(false);
                System.out.println("[FaceEnroll] Failed to open " + VIDEO_DEV + "!");
                if (!cancel.get()) sendFaceError(recv, 1, 0);
                return;
            }
            try {
                Bitmap bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.RGB_565);
                ByteBuffer bb = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 2).order(ByteOrder.nativeOrder());
                short[] raw = new short[WIDTH * HEIGHT];
                FaceDetector detector = new FaceDetector(WIDTH, HEIGHT, 1);
                FaceDetector.Face[] faces = new FaceDetector.Face[1];
                long deadline = System.currentTimeMillis() + 30000L;
                final boolean useOrb = FaceCam.hasEmbeddingModel();
                final int featLen = useOrb ? 128 : FaceMatcher.FEATURE_LEN;
                final int total = useOrb ? 12 : 20;
                int remaining = total;
                int captured = 0;
                float[] avgFeat = new float[featLen];
                float[] box = new float[5];

                while (!cancel.get() && remaining > 0) {
                    if (System.currentTimeMillis() > deadline) {
                        System.out.println("[FaceEnroll] Timeout reached");
                        break;
                    }
                    if (!FaceCam.grabFrameRgb565(raw)) {
                        Thread.sleep(40);
                        continue;
                    }
                    bb.rewind();
                    bb.asShortBuffer().put(raw);
                    bb.rewind();
                    bmp.copyPixelsFromBuffer(bb);

                    if (previewSurface != null && previewSurface.isValid()) {
                        try {
                            Canvas c = previewSurface.lockCanvas(null);
                            if (c != null) {
                                c.drawBitmap(bmp, null, new Rect(0, 0, c.getWidth(), c.getHeight()), null);
                                previewSurface.unlockCanvasAndPost(c);
                            }
                        } catch (Throwable ignored) {
                        }
                    }

                    float[] feat = null;
                    if (useOrb) {
                        feat = FaceCam.extractEmbedding(raw, box);
                    } else {
                        int n = detector.findFaces(bmp, faces);
                        if (n > 0 && faces[0] != null && faces[0].confidence() >= 0.4f) {
                            feat = FaceMatcher.extractFeatures(bmp, faces[0]);
                        }
                    }
                    if (feat != null && feat.length == featLen) {
                        for (int i = 0; i < featLen; i++) avgFeat[i] += feat[i];
                        captured++;
                        remaining--;
                        System.out.println("[FaceEnroll] Face detected (" + (useOrb ? "IR-SFace" : "Hist") + ")! Progress: remaining=" + remaining);
                        sendFaceAcquired(recv, 0, 0);
                        sendEnrollResult(recv, createFaceObject(userId), remaining);
                        Thread.sleep(80);
                    } else {
                        Thread.sleep(40);
                    }
                }

                if (!cancel.get() && remaining == 0 && captured > 0) {
                    if (useOrb) {
                        double n2 = 0.0;
                        for (int i = 0; i < featLen; i++) {
                            avgFeat[i] /= captured;
                            n2 += (double) avgFeat[i] * avgFeat[i];
                        }
                        double norm = Math.sqrt(n2);
                        if (norm > 1e-9) {
                            for (int i = 0; i < featLen; i++) avgFeat[i] = (float) (avgFeat[i] / norm);
                        }
                    } else {
                        for (int i = 0; i < featLen; i++) avgFeat[i] /= captured;
                    }
                    File out = getTemplateFile(userId);
                    FaceMatcher.saveTemplate(out, avgFeat);
                    System.out.println("[FaceEnroll] Enrollment finished successfully! Template saved: " + out);
                    sendEnrollResult(recv, createFaceObject(userId), 0);
                    notifyAllBioStateListeners(userId, true);
                } else {
                    System.out.println("[FaceEnroll] Enrollment stopped/cancelled (remaining=" + remaining + ")");
                    if (!cancel.get()) sendFaceError(recv, 3 /* TIMEOUT */, 0);
                }
            } catch (Throwable t) {
                t.printStackTrace();
                if (!cancel.get()) sendFaceError(recv, 1, 0);
            } finally {
                FaceCam.setEnrollPreview(false);
                FaceCam.closeCamera();
                if (previewSurface != null) {
                    try { previewSurface.release(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static void handleAuthentication(int userId, IBinder recv, boolean isBioRecv, AtomicBoolean cancel) {
        System.out.println("[FaceAuth] Starting authentication for user " + userId);
        float[] enrolled = FaceMatcher.loadTemplate(getTemplateFile(userId));
        if (enrolled == null) {
            System.out.println("[FaceAuth] No enrolled template for user " + userId);
            if (isBioRecv) sendBioAuthFailed(recv);
            else sendFaceAuthFailed(recv);
            return;
        }
        synchronized (sCamLock) {
            if (!FaceCam.openCamera(VIDEO_DEV)) {
                System.out.println("[FaceAuth] Failed to open " + VIDEO_DEV + "!");
                if (!cancel.get()) {
                    if (isBioRecv) sendBioError(recv, sActiveBioCookie, 1, 0);
                    else sendFaceAuthFailed(recv);
                }
                return;
            }
            try {
                Bitmap bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.RGB_565);
                ByteBuffer bb = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 2).order(ByteOrder.nativeOrder());
                short[] raw = new short[WIDTH * HEIGHT];
                FaceDetector detector = new FaceDetector(WIDTH, HEIGHT, 1);
                FaceDetector.Face[] faces = new FaceDetector.Face[1];

                long deadline = System.currentTimeMillis() + 6000L;
                boolean matched = false;
                final boolean useOrb = FaceCam.hasEmbeddingModel() && enrolled.length == 128;
                final float threshold = (enrolled.length == 128) ? 0.42f : 0.75f;
                float[] box = new float[5];

                while (!cancel.get()) {
                    if (System.currentTimeMillis() > deadline) {
                        System.out.println("[FaceAuth] Timeout reached");
                        break;
                    }
                    if (!FaceCam.grabFrameRgb565(raw)) {
                        Thread.sleep(40);
                        continue;
                    }
                    float[] cand = null;
                    if (useOrb) {
                        cand = FaceCam.extractEmbedding(raw, box);
                    } else if (enrolled.length == FaceMatcher.FEATURE_LEN) {
                        bb.rewind();
                        bb.asShortBuffer().put(raw);
                        bb.rewind();
                        bmp.copyPixelsFromBuffer(bb);
                        int n = detector.findFaces(bmp, faces);
                        if (n > 0 && faces[0] != null && faces[0].confidence() >= 0.4f) {
                            cand = FaceMatcher.extractFeatures(bmp, faces[0]);
                        }
                    }
                    if (cand != null && cand.length == enrolled.length) {
                        float sim = FaceMatcher.compare(enrolled, cand);
                        int pct = Math.round(sim * 100.0f);
                        System.out.println("[FaceAuth] Candidate (" + (useOrb ? "SFace" : "Hist") + ") similarity: " + pct + "% (thr=" + Math.round(threshold * 100) + "%)");
                        if (sim >= threshold) {
                            System.out.println("[FaceAuth] MATCH SUCCESS! Authenticating user " + userId + " (similarity=" + pct + "%)");
                            if (isBioRecv) sendBioAuthSucceeded(recv);
                            else sendFaceAuthSucceeded(recv, createFaceObject(userId), userId, false);
                            matched = true;
                            break;
                        }
                    }
                    Thread.sleep(40);
                }

                if (!matched && !cancel.get()) {
                    System.out.println("[FaceAuth] Authentication failed/timed out");
                    if (isBioRecv) sendBioAuthFailed(recv);
                    else sendFaceAuthFailed(recv);
                }
            } catch (Throwable t) {
                t.printStackTrace();
                if (!cancel.get()) {
                    if (isBioRecv) sendBioAuthFailed(recv);
                    else sendFaceAuthFailed(recv);
                }
            } finally {
                FaceCam.setEnrollPreview(false);
                FaceCam.closeCamera();
            }
        }
    }

    private static void sendEnrollResult(IBinder recv, Parcelable face, int remaining) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeTypedObject(face, 0);
            p.writeInt(remaining);
            recv.transact(RECV_ON_ENROLL_RESULT, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFaceAcquired(IBinder recv, int acquiredInfo, int vendorCode) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeInt(acquiredInfo);
            p.writeInt(vendorCode);
            recv.transact(RECV_ON_ACQUIRED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFaceAuthSucceeded(IBinder recv, Parcelable face, int userId, boolean isStrong) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeTypedObject(face, 0);
            p.writeInt(userId);
            p.writeBoolean(isStrong);
            recv.transact(RECV_ON_AUTH_SUCCEEDED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFaceDetected(IBinder recv, int sensorId, int userId, boolean isStrong) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeInt(sensorId);
            p.writeInt(userId);
            p.writeBoolean(isStrong);
            recv.transact(RECV_ON_FACE_DETECTED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFaceAuthFailed(IBinder recv) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            recv.transact(RECV_ON_AUTH_FAILED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFaceError(IBinder recv, int error, int vendorCode) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeInt(error);
            p.writeInt(vendorCode);
            recv.transact(RECV_ON_ERROR, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFaceRemoved(IBinder recv, Parcelable face) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeTypedObject(face, 0);
            p.writeInt(0);
            recv.transact(RECV_ON_REMOVED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFeatureSet(IBinder recv, boolean success, int feature) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeBoolean(success);
            p.writeInt(feature);
            recv.transact(RECV_ON_FEATURE_SET, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendFeatureGet(IBinder recv, boolean success, int[] features, boolean[] values) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeBoolean(success);
            p.writeIntArray(features);
            p.writeBooleanArray(values);
            recv.transact(RECV_ON_FEATURE_GET, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendChallengeGenerated(IBinder recv, int sensorId, int userId, long challenge) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IFACE_RECV_DESC);
            p.writeInt(sensorId);
            p.writeInt(userId);
            p.writeLong(challenge);
            recv.transact(RECV_ON_CHALLENGE_GENERATED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendBioAuthSucceeded(IBinder recv) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IBIO_RECV_DESC);
            p.writeInt(SENSOR_ID);
            p.writeByteArray(new byte[69]); // dummy HAT
            recv.transact(BRECV_ON_AUTH_SUCCEEDED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void sendBioAuthFailed(IBinder recv) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IBIO_RECV_DESC);
            p.writeInt(SENSOR_ID);
            recv.transact(BRECV_ON_AUTH_FAILED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void notifyReadyForAuthentication(long requestId, int cookie) {
        try {
            IBinder b = sBioServiceBinder;
            if (b == null) {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "biometric");
                sBioServiceBinder = b;
            }
            if (b == null) {
                System.out.println("[FaceDaemon] onReadyForAuthentication skipped: biometric binder null");
                return;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken("android.hardware.biometrics.IBiometricService");
                data.writeLong(requestId);
                data.writeInt(cookie);
                b.transact(13, data, reply, 0);
                reply.readException();
                System.out.println("[FaceDaemon] onReadyForAuthentication(req=" + requestId + ", cookie=" + cookie + ") OK");
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Throwable t) {
            System.out.println("[FaceDaemon] onReadyForAuthentication failed: " + t);
            t.printStackTrace();
        }
    }

    private static void sendBioError(IBinder recv, int cookie, int error, int vendorCode) {
        if (recv == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IBIO_RECV_DESC);
            p.writeInt(SENSOR_ID);
            p.writeInt(cookie);
            p.writeInt(error);
            p.writeInt(vendorCode);
            recv.transact(BRECV_ON_ERROR, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            p.recycle();
        }
    }

    private static void notifyExistingEnrollments(IBinder listener) {
        if (listener == null) return;
        sendBioEnrollmentsChanged(listener, 0, isUserEnrolled(0));
        sendBioEnrollmentsChanged(listener, 10, isUserEnrolled(10));
        File dir = new File(TEMPLATE_DIR);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (n.startsWith("user_") && n.endsWith(".dat")) {
                    try {
                        int uid = Integer.parseInt(n.substring(5, n.length() - 4));
                        if (uid != 0 && uid != 10) {
                            sendBioEnrollmentsChanged(listener, uid, isUserEnrolled(uid));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static void notifyAllBioStateListeners(int userId, boolean hasEnrollments) {
        for (IBinder listener : sBioStateListeners) {
            if (!sendBioEnrollmentsChanged(listener, userId, hasEnrollments)) {
                sBioStateListeners.remove(listener);
            }
        }
    }

    private static void runCamSelfTest() {
        boolean hasOrt = FaceCam.hasEmbeddingModel();
        System.out.println("[CamSelfTest] hasEmbeddingModel=" + hasOrt + " Opening " + VIDEO_DEV + "...");
        if (!FaceCam.openCamera(VIDEO_DEV)) {
            System.out.println("[CamSelfTest] openCamera FAILED");
            return;
        }
        try {
            short[] raw = new short[WIDTH * HEIGHT];
            Bitmap bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.RGB_565);
            ByteBuffer bb = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 2).order(ByteOrder.nativeOrder());
            FaceDetector detector = new FaceDetector(WIDTH, HEIGHT, 1);
            FaceDetector.Face[] faces = new FaceDetector.Face[1];
            float[] box = new float[5];
            int okFrames = 0;
            for (int i = 0; i < 20 && okFrames < 3; i++) {
                if (FaceCam.grabFrameRgb565(raw)) {
                    int nonZero = 0;
                    for (int k = 0; k < raw.length; k += 17) {
                        if (raw[k] != 0) nonZero++;
                    }
                    long t0 = System.currentTimeMillis();
                    float[] emb = hasOrt ? FaceCam.extractEmbedding(raw, box) : null;
                    long dt = System.currentTimeMillis() - t0;
                    bb.rewind();
                    bb.asShortBuffer().put(raw);
                    bb.rewind();
                    bmp.copyPixelsFromBuffer(bb);
                    int n = detector.findFaces(bmp, faces);
                    float conf = (n > 0 && faces[0] != null) ? faces[0].confidence() : 0.0f;
                    System.out.println("[CamSelfTest] frame#" + i + " nonZeroSample=" + nonZero
                            + " fdFaces=" + n + " fdConf=" + conf
                            + " ortScore=" + box[4] + " embLen=" + (emb == null ? 0 : emb.length)
                            + " ortMs=" + dt);
                    okFrames++;
                }
                Thread.sleep(60);
            }
            System.out.println("[CamSelfTest] done okFrames=" + okFrames);
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            FaceCam.closeCamera();
        }
    }

    private static boolean sendBioEnrollmentsChanged(IBinder listener, int userId, boolean hasEnrollments) {
        if (listener == null || !listener.isBinderAlive()) return false;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(IBIO_STATE_LISTENER_DESC);
            p.writeInt(userId);
            p.writeInt(SENSOR_ID);
            p.writeBoolean(hasEnrollments);
            listener.transact(BIO_STATE_ON_ENROLLMENTS_CHANGED, p, null, IBinder.FLAG_ONEWAY);
            System.out.println("[FaceDaemon] Sent onEnrollmentsChanged(user=" + userId + ", enrolled=" + hasEnrollments + ")");
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            p.recycle();
        }
    }
}
