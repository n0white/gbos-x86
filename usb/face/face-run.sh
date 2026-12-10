#!/system/bin/sh
# Wait until BiometricService and stock FaceService are registered before GbosFaceDaemon
# replaces 'face' in ServiceManager and registers sensor ID 0 with BiometricService.
i=0
while [ "$i" -lt 400 ]; do
  if service check biometric 2>/dev/null | grep -q ": found$" &&
     service check face 2>/dev/null | grep -q ": found$"; then
    break
  fi
  i=$((i + 1))
  sleep 0.05
done

# Background watcher: wait until GbosFaceDaemon registers sensor 0 (modality 8) and
# SystemUI finishes starting, then restart SystemUI once if it cached the empty stock
# FaceService before GbosFaceDaemon replaced 'face' in ServiceManager. Also seeds the
# initial keyguard defaults once per /data after user 10 & settings are ready.
(
  j=0
  while [ "$j" -lt 120 ]; do
    if dumpsys biometric 2>/dev/null | grep -q "modality 8"; then
      break
    fi
    j=$((j + 1))
    sleep 0.25
  done

  k=0
  while [ "$k" -lt 60 ]; do
    if [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ] &&
       service check settings 2>/dev/null | grep -q ": found$"; then
      break
    fi
    k=$((k + 1))
    sleep 0.5
  done

  if [ ! -e /data/system/gbos_face_templates/.defaults_done ]; then
    mkdir -p /data/system/gbos_face_templates 2>/dev/null
    chmod 0700 /data/system/gbos_face_templates 2>/dev/null
    for u in 0 10; do
      [ "$(settings get secure --user "$u" face_unlock_keyguard_enabled 2>/dev/null)" = "null" ] &&         settings put secure --user "$u" face_unlock_keyguard_enabled 1 2>/dev/null
      [ "$(settings get secure --user "$u" face_unlock_dismisses_keyguard 2>/dev/null)" = "null" ] &&         settings put secure --user "$u" face_unlock_dismisses_keyguard 1 2>/dev/null
    done
    : > /data/system/gbos_face_templates/.defaults_done 2>/dev/null
  fi

  # Allow user switch (user 10) / SystemUI FaceManager initialization to settle, then
  # verify every SystemUI instance sees SupportsFaceDetection: true.
  sleep 3
  m=0
  while [ "$m" -lt 20 ]; do
    dump=$(dumpsys activity service com.android.systemui 2>/dev/null)
    total=$(printf '%s
' "$dump" | grep -c "DeviceEntryFaceAuthRepositoryImpl state:" || true)
    ready=$(printf '%s
' "$dump" | grep -c "SupportsFaceDetection: true" || true)
    if [ "$total" -gt 0 ]; then
      if [ "$ready" -lt "$total" ]; then
        killall com.android.systemui 2>/dev/null
      fi
      break
    fi
    m=$((m + 1))
    sleep 0.5
  done
) &

export LD_LIBRARY_PATH=/postinstall/gbos/face
export CLASSPATH=/postinstall/gbos/face/face_daemon.dex
exec /system/bin/app_process /postinstall/gbos/face com.gbos.face.FaceDaemon
