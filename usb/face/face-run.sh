#!/system/bin/sh
# Wait until BiometricService is up before registering GbosFaceDaemon as 'face'.
i=0
while [ "$i" -lt 120 ]; do
  if service check biometric 2>/dev/null | grep -q ": found$"; then
    break
  fi
  i=$((i + 1))
  sleep 0.25
done

# Seed initial keyguard face unlock defaults once per /data (preserves user's later toggle).
if [ ! -e /data/system/gbos_face_templates/.defaults_done ]; then
  mkdir -p /data/system/gbos_face_templates 2>/dev/null
  chmod 0700 /data/system/gbos_face_templates 2>/dev/null
  for u in 0 10; do
    [ "$(settings get secure --user "$u" face_unlock_keyguard_enabled 2>/dev/null)" = "null" ] &&       settings put secure --user "$u" face_unlock_keyguard_enabled 1 2>/dev/null
    [ "$(settings get secure --user "$u" face_unlock_dismisses_keyguard 2>/dev/null)" = "null" ] &&       settings put secure --user "$u" face_unlock_dismisses_keyguard 1 2>/dev/null
  done
  : > /data/system/gbos_face_templates/.defaults_done 2>/dev/null
fi

export LD_LIBRARY_PATH=/postinstall/gbos/face
export CLASSPATH=/postinstall/gbos/face/face_daemon.dex
exec /system/bin/app_process /postinstall/gbos/face com.gbos.face.FaceDaemon
