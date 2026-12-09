#!/system/bin/sh
# Speaker sound profile for Surface Laptop 7 (dras DSP: EQ + compressor).
# Usage (root):  sh /postinstall/gbos/audio/audio-profile.sh flat|balanced|bass|vocal|apply|status
#   flat      no processing (stock sound)
#   balanced  warmer lows, clearer vocals, more air, mild loudness  (default)
#   bass      stronger low end
#   vocal     speech / podcasts / video calls
G=/postinstall/gbos
S=$G/surface
T=$G/audio/gbos-hda-pch            # template dir: copied into the generated card config at every boot
L=/vendor/etc/audio/gbos-gen       # live config used by the audio HAL
if [ -d "$G/audio/dsp" ]; then P=$G/audio/dsp; else P=$S/dsp; fi
CUR=$S/speaker_profile
want=${1:-apply}
# /postinstall is read-only in Android (hook.sh gbos_postinstall_lockdown). This script writes the stick (speaker_profile, the dsp.ini
# template), so it re-runs itself in a mount namespace of its own where /postinstall is writable; apps never see it writable.
if [ "$want" != status ] && [ -z "$GBOS_STICK_RW" ] && grep -q '^[^ ]* /postinstall [^ ]* ro[, ]' /proc/mounts 2>/dev/null; then
  exec env GBOS_STICK_RW=1 unshare -m /system/bin/sh -c 'mount -o remount,bind,rw /postinstall && exec /system/bin/sh "$0" "$@"' "$0" "$@"
fi
[ "$want" = status ] && { echo "profile: $(cat $CUR 2>/dev/null || echo bass)"; ls $L/dsp.ini 2>&1; exit 0; }
[ "$want" = apply ] && want=$(cat $CUR 2>/dev/null || echo bass)
case "$want" in flat|balanced|bass|vocal) ;; *) echo "unknown profile: $want"; exit 1;; esac
mkdir -p $S 2>/dev/null
echo "$want" > $CUR
if [ "$want" = flat ]; then
  rm -f $T/dsp.ini $L/dsp.ini
else
  dspx=
  grep -qsx '2496x1664' /sys/class/drm/card*-eDP-1/modes 2>/dev/null && [ -f "$P/dsp_15_$want.ini" ] && dspx="15_"
  src="$P/dsp_${dspx}${want}.ini"
  [ -f "$src" ] || { echo "missing $src"; exit 1; }
  cp -f "$src" $T/dsp.ini
  [ -d $L ] && { cp -f "$src" $L/dsp.ini; chmod 0644 $L/dsp.ini; }
fi
# Restart only the audio HAL (never touches the sound driver); skip when nothing is live yet
[ -d $L ] && [ "$2" != norestart ] && setprop ctl.restart vendor.audio-hal-aidl
echo "speaker profile: $want"
