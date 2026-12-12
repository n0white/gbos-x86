#!/system/bin/sh
# sleep-guard.sh: Lid & Sleep Guard + Power Profile Daemon for Surface Laptop 7 (Intel Lunar Lake) on gbOS86
# Manages lid close / open events, prevents unhandled s2idle sleep freezes,
# and dynamically optimizes Intel P-state / EPP power profiles.

# Exit immediately on non-Surface hardware
if ! grep -qi 'Surface' /sys/class/dmi/id/product_name 2>/dev/null; then
    exit 0
fi

PROFILE_FILE="/data/local/tmp/gbos_surface_power_profile"
KSU_PROFILE_FILE="/data/adb/modules/gbos_surface_touchpad_fix/active_profile"

if [ -f "$KSU_PROFILE_FILE" ]; then
    PROFILE_FILE="$KSU_PROFILE_FILE"
elif [ ! -f "$PROFILE_FILE" ]; then
    echo "balance_performance" > "$PROFILE_FILE" 2>/dev/null
fi
chmod 0666 "$PROFILE_FILE" 2>/dev/null

# Ensure sysfs nodes are readable by non-root Android apps
chmod 0644 /sys/devices/system/cpu/cpu*/cpufreq/energy_performance_preference 2>/dev/null
chmod 0644 /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq 2>/dev/null
chmod 0644 /sys/devices/system/cpu/cpu*/cpufreq/scaling_max_freq 2>/dev/null
chmod 0644 /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor 2>/dev/null
chmod 0644 /sys/devices/system/cpu/intel_pstate/* 2>/dev/null
chmod 0644 /sys/firmware/acpi/platform_profile 2>/dev/null
chmod 0644 /sys/class/power_supply/*/capacity /sys/class/power_supply/*/status /sys/class/power_supply/*/power_now /sys/class/power_supply/*/current_now /sys/class/power_supply/*/voltage_now 2>/dev/null

apply_cpu_profile() {
  mode="$1"
  case "$mode" in
    power)
      gov="powersave"
      epp="power"
      max_freq="1200000"
      no_turbo="1"
      max_pct="30"
      plat="low-power"
      ;;
    balance_power)
      gov="powersave"
      epp="balance_power"
      max_freq="2200000"
      no_turbo="1"
      max_pct="55"
      plat="balanced"
      ;;
    balance_performance)
      gov="powersave"
      epp="balance_performance"
      max_freq="3800000"
      no_turbo="0"
      max_pct="85"
      plat="balanced"
      ;;
    performance)
      gov="performance"
      epp="performance"
      max_freq="4900000"
      no_turbo="0"
      max_pct="100"
      plat="performance"
      ;;
    *)
      gov="powersave"
      epp="balance_performance"
      max_freq="3800000"
      no_turbo="0"
      max_pct="85"
      plat="balanced"
      ;;
  esac

  # 1. Set scaling_governor
  for g in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do
    echo "$gov" > "$g" 2>/dev/null
  done

  # 2. Set frequency cap and turbo state
  if [ "$no_turbo" = "0" ]; then
    echo 0 > /sys/devices/system/cpu/intel_pstate/no_turbo 2>/dev/null
    echo "$max_pct" > /sys/devices/system/cpu/intel_pstate/max_perf_pct 2>/dev/null
  fi
  for m in /sys/devices/system/cpu/cpu*/cpufreq/scaling_max_freq; do
    echo "$max_freq" > "$m" 2>/dev/null
  done
  if [ "$no_turbo" = "1" ]; then
    echo "$max_pct" > /sys/devices/system/cpu/intel_pstate/max_perf_pct 2>/dev/null
    echo 1 > /sys/devices/system/cpu/intel_pstate/no_turbo 2>/dev/null
  fi

  # 3. Set energy_performance_preference
  for e in /sys/devices/system/cpu/cpu*/cpufreq/energy_performance_preference; do
    echo "$epp" > "$e" 2>/dev/null
  done

  if [ -w /sys/firmware/acpi/platform_profile ]; then
    echo "$plat" > /sys/firmware/acpi/platform_profile 2>/dev/null
  fi
}

sync_app_desired_files() {
  target_prof="$1"
  for pkg_dir in /data/user/10/com.gbos.surfacepower /data/user/0/com.gbos.surfacepower; do
    [ -d "$pkg_dir" ] || continue
    app_dir="$pkg_dir/files"
    mkdir -p "$app_dir" 2>/dev/null
    owner=$(stat -c "%u:%g" "$pkg_dir" 2>/dev/null)
    req_file="$app_dir/desired_profile.txt"
    echo "$target_prof" > "$req_file" 2>/dev/null
    [ -n "$owner" ] && chown "$owner" "$app_dir" "$req_file" 2>/dev/null
    chcon --reference="$pkg_dir" "$app_dir" "$req_file" 2>/dev/null
    chmod 0777 "$app_dir" 2>/dev/null
    chmod 0666 "$req_file" 2>/dev/null
  done
}

nos2idle=0
if grep -q '^SURFACE_NOS2IDLE=1$' /postinstall/gbos/gbos.cfg 2>/dev/null; then
  nos2idle=1
fi
if [ "$nos2idle" = "1" ]; then
  guard_mode="active"
  echo "gbos_nos2idle" > /sys/power/wake_lock 2>/dev/null
else
  guard_mode="s0ix"
  echo "gbos_nos2idle" > /sys/power/wake_unlock 2>/dev/null
fi

# Mask & disable broken ACPI GPE 0xAB (_GPE._LAB.SLAB) on Surface Laptop 7
if [ -w /sys/firmware/acpi/interrupts/gpeAB ]; then
  echo mask > /sys/firmware/acpi/interrupts/gpeAB 2>/dev/null
  echo disable > /sys/firmware/acpi/interrupts/gpeAB 2>/dev/null
fi

# Force a driverless unused PCI controller into D3hot via PCI PMCSR so it does not
# block S0i2.1/S0i2.2/S0i3.0 (e.g. THC0 after failed quicki2c probe and OSE0).
pci_force_d3hot() {
  _pfd_dev="$1"
  _pfd_expect="$2"
  _pfd_cap_off="$3"
  _pfd_clear_cmd="$4"
  _pfd_sys="/sys/bus/pci/devices/$_pfd_dev"
  [ -d "$_pfd_sys" ] && [ ! -e "$_pfd_sys/driver" ] && [ -w "$_pfd_sys/config" ] || return 0
  _pfd_vid=$(cat "$_pfd_sys/vendor" 2>/dev/null)
  _pfd_did=$(cat "$_pfd_sys/device" 2>/dev/null)
  [ "${_pfd_vid}:${_pfd_did}" = "$_pfd_expect" ] || return 0
  [ "$(od -An -tx1 -j "$_pfd_cap_off" -N 1 "$_pfd_sys/config" 2>/dev/null | tr -d ' \n')" = "01" ] || return 0
  [ -w "$_pfd_sys/power/control" ] && echo on > "$_pfd_sys/power/control" 2>/dev/null
  if [ "$_pfd_clear_cmd" = "1" ]; then
    printf '\000\000' | dd of="$_pfd_sys/config" bs=1 seek=4 count=2 conv=notrunc 2>/dev/null
  fi
  printf '\013\000' | dd of="$_pfd_sys/config" bs=1 seek=$((_pfd_cap_off + 4)) count=2 conv=notrunc 2>/dev/null
}

# Apply S0ix deep-sleep power policy at startup and on every post-s2idle resume:
# firmware resets driverless PCI PMCSR back to D0 on wake, so D3hot must be re-applied.
apply_s0ix_pm_policy() {
  pci_force_d3hot 0000:00:10.0 0x8086:0xa848 112 1
  pci_force_d3hot 0000:00:13.0 0x8086:0xa862 80 0

  # Keep 0000:00:10.1 (touchpad) on while awake to prevent D3 cursor stutters, and
  # never set ctrl=auto on 0000:00:14.7 (BT) or 0000:00:14.3 (Wi-Fi).
  for _pci in 0000:00:0a.0 0000:00:14.2 0000:00:1e.0 0000:a1:00.0; do
    [ -w "/sys/bus/pci/devices/$_pci/power/control" ] && echo auto > "/sys/bus/pci/devices/$_pci/power/control" 2>/dev/null
  done

  [ -w /sys/module/pcie_aspm/parameters/policy ] && echo powersupersave > /sys/module/pcie_aspm/parameters/policy 2>/dev/null

  iw phy phy0 wowlan disable 2>/dev/null
  [ -w /sys/bus/pci/devices/0000:00:14.3/power/wakeup ] && echo disabled > /sys/bus/pci/devices/0000:00:14.3/power/wakeup 2>/dev/null
  [ -w /sys/bus/pci/devices/0000:00:1c.0/power/wakeup ] && echo disabled > /sys/bus/pci/devices/0000:00:1c.0/power/wakeup 2>/dev/null
  for _acpi_wk in CNVW RP01; do
    if grep -q "^${_acpi_wk}[[:space:]].*\*enabled" /proc/acpi/wakeup 2>/dev/null; then
      echo "$_acpi_wk" > /proc/acpi/wakeup 2>/dev/null
    fi
  done
}

apply_s0ix_pm_policy
[ -w /sys/bus/pci/devices/0000:00:10.1/power/control ] && echo on > /sys/bus/pci/devices/0000:00:10.1/power/control 2>/dev/null
renice -n -10 $(pidof iptsd 2>/dev/null) 2>/dev/null || true

# Enable async PM resume on Surface Serial Hub so it runs in parallel with GPU/audio
[ -w /sys/bus/serial/devices/serial0-0/power/async ] && echo enabled > /sys/bus/serial/devices/serial0-0/power/async 2>/dev/null

# Ensure lid & power button can wake from s2idle
for _wk in /sys/bus/acpi/devices/PNP0C0D:00/power/wakeup /sys/devices/LNXSYSTM:00/LNXSYBUS:00/MSHW0040:00/*/power/wakeup; do
  [ -w "$_wk" ] && echo enabled > "$_wk" 2>/dev/null
done

# Recover Intel PCIe Bluetooth (0000:00:14.7) if it entered error state after boot
# or resume: perform D3cold ACPI WRST power-cycle + PCIe FLR + module reload (up to 3x/boot).
recover_bt_if_stuck() {
  [ -d /sys/bus/pci/devices/0000:00:14.7 ] || return 0
  now_sec=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
  now_sec=${now_sec:-0}
  [ "$now_sec" -ge 35 ] || return 0
  [ "$bt_recoveries" -lt 3 ] || return 0
  [ "$((now_sec - bt_last_try))" -ge 25 ] || return 0

  _bt_last=$(dmesg | grep "Bluetooth: hci0:" | grep -E "Intel Soft Reset failed|Controller in error|Fseq status: Success" | tail -n 1)
  [ -n "$_bt_last" ] || return 0
  case "$_bt_last" in
    *"Fseq status: Success"*) return 0 ;;
  esac

  bt_recoveries=$((bt_recoveries + 1))
  _bt_ko="/postinstall/gbos/modules/lib/modules/$(uname -r)/kernel/drivers/bluetooth/btintel_pcie.ko"
  rmmod btintel_pcie 2>/dev/null
  echo auto > /sys/bus/pci/devices/0000:00:14.7/power/control 2>/dev/null
  sleep 2
  echo on > /sys/bus/pci/devices/0000:00:14.7/power/control 2>/dev/null
  [ -w /sys/bus/pci/devices/0000:00:14.7/reset ] && echo 1 > /sys/bus/pci/devices/0000:00:14.7/reset 2>/dev/null
  sleep 1
  if [ -f "$_bt_ko" ]; then
    insmod "$_bt_ko" 2>/dev/null
  else
    modprobe btintel_pcie 2>/dev/null
  fi

  _i=0
  _bt_ok=0
  while [ "$_i" -lt 8 ]; do
    _bt_last=$(dmesg | grep "Bluetooth: hci0:" | grep -E "Intel Soft Reset failed|Controller in error|Fseq status: Success" | tail -n 1)
    case "$_bt_last" in
      *"Fseq status: Success"*)
        _bt_ok=1
        break
        ;;
    esac
    sleep 1
    _i=$((_i + 1))
  done

  bt_last_try=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
  bt_last_try=${bt_last_try:-$now_sec}
  if [ "$_bt_ok" = "1" ] && [ "$(settings get global bluetooth_on 2>/dev/null | tr -d ' \r\n')" = "1" ]; then
    cmd bluetooth_manager enable 2>/dev/null
  fi
}

ensure_u0_nlp_consent() {
  if ! content query --user 0 --uri content://com.google.settings/partner --where "name='network_location_opt_in'" 2>/dev/null | grep -q "value=1"; then
    if content query --user 0 --uri content://com.google.settings/partner --where "name='network_location_opt_in'" 2>/dev/null | grep -q "network_location_opt_in"; then
      content update --user 0 --uri content://com.google.settings/partner --bind value:s:1 --where "name='network_location_opt_in'" 2>/dev/null
    else
      content insert --user 0 --uri content://com.google.settings/partner --bind name:s:network_location_opt_in --bind value:s:1 2>/dev/null
    fi
  fi
}

get_tp_wakeup_irqs() {
  awk '/0000:00:10\.1:wakeup/{s=0; for(i=2;i<=NF;i++) if($i~/^[0-9]+$/) s+=$i; print s; exit}' /proc/interrupts 2>/dev/null
}

wake_display() {
  for inh in /sys/class/input/input*/inhibited; do
    [ -w "$inh" ] && echo 0 > "$inh" 2>/dev/null
  done
  cmd power wakeup 2>/dev/null
  echo 0 > /sys/class/backlight/intel_backlight/bl_power 2>/dev/null
  cur_brt=$(cat /sys/class/backlight/intel_backlight/brightness 2>/dev/null)
  if [ "$cur_brt" = "0" ]; then
    echo "$saved_brt" > /sys/class/backlight/intel_backlight/brightness 2>/dev/null
  fi
}

settings put global lid_behavior 1 2>/dev/null
iw dev wlan0 set power_save off 2>/dev/null

# Ensure Location & Smartspace lockscreen weather permissions are enabled
for _u in 10 0; do
  settings --user "$_u" put secure location_mode 3 2>/dev/null
  settings --user "$_u" put secure smartspace_pref_weather_key 1 2>/dev/null
  for _pkg in com.google.android.googlequicksearchbox com.google.android.apps.weather com.google.android.as; do
    pm grant --user "$_u" "$_pkg" android.permission.ACCESS_FINE_LOCATION 2>/dev/null
    pm grant --user "$_u" "$_pkg" android.permission.ACCESS_COARSE_LOCATION 2>/dev/null
    pm grant --user "$_u" "$_pkg" android.permission.ACCESS_BACKGROUND_LOCATION 2>/dev/null
  done
done
ensure_u0_nlp_consent

# Rebind SystemUI Smartspace to User 10 after user switch completes while User 10
# is still locked (avoiding a post-unlock SystemUI restart / double-unlock prompt).
if [ ! -e /dev/.gbos_smartspace_rebound ] && [ "$(getprop sys.user.10.ce_available 2>/dev/null)" != "true" ]; then
  touch /dev/.gbos_smartspace_rebound 2>/dev/null
  (
    _w=0
    while [ "$_w" -lt 120 ]; do
      [ "$(getprop sys.user.10.ce_available 2>/dev/null)" = "true" ] && break
      if [ "$(am get-current-user 2>/dev/null | tr -d ' \r\n')" = "10" ]; then
        ensure_u0_nlp_consent
        sleep 1
        if [ "$(getprop sys.user.10.ce_available 2>/dev/null)" != "true" ]; then
          killall com.android.systemui 2>/dev/null || pkill -f '^com\.android\.systemui$' 2>/dev/null
        fi
        break
      fi
      sleep 1
      _w=$((_w + 1))
    done
  ) &
fi

# Check if User 10 already requested a profile before daemon restart
if [ -f /data/user/10/com.gbos.surfacepower/files/desired_profile.txt ]; then
  u10_prof=$(cat /data/user/10/com.gbos.surfacepower/files/desired_profile.txt 2>/dev/null | tr -d ' \r\n')
  case "$u10_prof" in
    power|balance_power|balance_performance|performance)
      echo "$u10_prof" > "$PROFILE_FILE" 2>/dev/null
      ;;
  esac
fi

active_profile=$(cat "$PROFILE_FILE" 2>/dev/null | tr -d ' \r\n')
[ -z "$active_profile" ] && active_profile="balance_performance"
sync_app_desired_files "$active_profile"
apply_cpu_profile "$active_profile"
last_applied_profile="$active_profile"

last_lid="open"
saved_brt=26786
last_iptsd_pid=""
bt_recoveries=0
bt_last_try=0
need_wifi_refresh=0
last_tp_wk=$(get_tp_wakeup_irqs)
last_susp="$(cat /sys/power/suspend_stats/success 2>/dev/null):$(cat /sys/power/suspend_stats/fail 2>/dev/null)"

while true; do
  [ "$nos2idle" = "1" ] && echo "gbos_nos2idle" > /sys/power/wake_lock 2>/dev/null

  # Keep iptsd at higher scheduling priority across respawns
  cur_iptsd_pid=$(pidof iptsd 2>/dev/null)
  if [ -n "$cur_iptsd_pid" ] && [ "$cur_iptsd_pid" != "$last_iptsd_pid" ]; then
    renice -n -10 $cur_iptsd_pid 2>/dev/null
    last_iptsd_pid="$cur_iptsd_pid"
  fi

  # After waking from s2idle (including aborted suspends where quickspi already
  # ran suspend/resume), quickspi resets the touchpad out of IPTS raw mode;
  # restart iptsd (iptsd-run.sh respawns it) so multitouch gestures resume immediately.
  cur_susp="$(cat /sys/power/suspend_stats/success 2>/dev/null):$(cat /sys/power/suspend_stats/fail 2>/dev/null)"
  if [ "$cur_susp" != "$last_susp" ]; then
    last_susp="$cur_susp"
    killall iptsd 2>/dev/null
    last_iptsd_pid=""
    if [ -w /sys/firmware/acpi/interrupts/gpeAB ]; then
      echo mask > /sys/firmware/acpi/interrupts/gpeAB 2>/dev/null
      echo disable > /sys/firmware/acpi/interrupts/gpeAB 2>/dev/null
    fi
    apply_s0ix_pm_policy
    [ -w /sys/bus/pci/devices/0000:00:10.1/power/control ] && echo on > /sys/bus/pci/devices/0000:00:10.1/power/control 2>/dev/null

    # If the touchpad GPIO IRQ woke us from s2idle while the lid is open, wake Android's display
    # immediately before autosleep puts the system back to sleep.
    cur_tp_wk=$(get_tp_wakeup_irqs)
    lid_now="open"
    grep -q "closed" /proc/acpi/button/lid/*/state 2>/dev/null && lid_now="closed"
    if [ "$lid_now" = "open" ] && [ -n "$cur_tp_wk" ] && [ "$cur_tp_wk" != "$last_tp_wk" ]; then
      wake_display
    fi
    last_tp_wk="$cur_tp_wk"
    need_wifi_refresh=1
  fi

  # Check if companion app requested a profile change
  for pkg_dir in /data/user/10/com.gbos.surfacepower /data/user/0/com.gbos.surfacepower; do
    [ -d "$pkg_dir" ] || continue
    app_dir="$pkg_dir/files"
    if [ ! -d "$app_dir" ]; then
      mkdir -p "$app_dir" 2>/dev/null
      owner=$(stat -c "%u:%g" "$pkg_dir" 2>/dev/null)
      [ -n "$owner" ] && chown "$owner" "$app_dir" 2>/dev/null
      chcon --reference="$pkg_dir" "$app_dir" 2>/dev/null
      chmod 0777 "$app_dir" 2>/dev/null
    fi
    req_file="$app_dir/desired_profile.txt"
    if [ -f "$req_file" ]; then
      req=$(cat "$req_file" 2>/dev/null | tr -d ' \r\n')
      case "$req" in
        power|balance_power|balance_performance|performance)
          if [ "$req" != "$active_profile" ]; then
            active_profile="$req"
            echo "$active_profile" > "$PROFILE_FILE" 2>/dev/null
            sync_app_desired_files "$active_profile"
            break
          fi
          ;;
      esac
    else
      sync_app_desired_files "$active_profile"
    fi
  done

  lid_state="open"
  if grep -q "closed" /proc/acpi/button/lid/*/state 2>/dev/null; then
    lid_state="closed"
  fi
  dpms_state=$(cat /sys/class/drm/card0-eDP-1/dpms 2>/dev/null)
  cur_brt=$(cat /sys/class/backlight/intel_backlight/brightness 2>/dev/null)
  if [ -n "$cur_brt" ] && [ "$cur_brt" -gt 100 ] 2>/dev/null; then
    saved_brt=$cur_brt
  fi

  if [ "$lid_state" = "closed" ] || [ "$dpms_state" = "Off" ]; then
    if [ "$last_lid" != "closed" ]; then
      apply_cpu_profile "power"
      last_applied_profile="power"
      [ -w /sys/bus/pci/devices/0000:00:10.1/power/control ] && echo auto > /sys/bus/pci/devices/0000:00:10.1/power/control 2>/dev/null
      iw phy phy0 wowlan disable 2>/dev/null
      iw dev wlan0 set power_save on 2>/dev/null
      last_lid="closed"
    fi
    if [ "$lid_state" = "closed" ]; then
      [ -w /sys/bus/pci/devices/0000:00:10.1/power/wakeup ] && echo disabled > /sys/bus/pci/devices/0000:00:10.1/power/wakeup 2>/dev/null
      sleep 5
    else
      [ -w /sys/bus/pci/devices/0000:00:10.1/power/wakeup ] && echo enabled > /sys/bus/pci/devices/0000:00:10.1/power/wakeup 2>/dev/null
      sleep 1
    fi
    continue
  else
    if [ "$last_lid" = "closed" ]; then
      [ -w /sys/bus/pci/devices/0000:00:10.1/power/wakeup ] && echo enabled > /sys/bus/pci/devices/0000:00:10.1/power/wakeup 2>/dev/null
      [ -w /sys/bus/pci/devices/0000:00:10.1/power/control ] && echo on > /sys/bus/pci/devices/0000:00:10.1/power/control 2>/dev/null
      apply_cpu_profile "$active_profile"
      last_applied_profile="$active_profile"
      wake_display
      iw dev wlan0 set power_save off 2>/dev/null
      last_lid="open"
    else
      cur_sys_epp=$(cat /sys/devices/system/cpu/cpu0/cpufreq/energy_performance_preference 2>/dev/null | tr -d ' \r\n')
      if [ "$active_profile" != "$last_applied_profile" ] || [ "$cur_sys_epp" != "$active_profile" ]; then
        apply_cpu_profile "$active_profile"
        last_applied_profile="$active_profile"
      fi
    fi
  fi

  # Re-associate wlan0 once after s2idle resume to clear degraded iwlmld RX rate/aggregation,
  # and keep Wi-Fi power_save off while awake.
  if [ "$need_wifi_refresh" = "1" ]; then
    need_wifi_refresh=0
    if iw dev wlan0 link 2>/dev/null | grep -q "Connected to"; then
      iw dev wlan0 disconnect 2>/dev/null
      sleep 2
    fi
    iw dev wlan0 set power_save off 2>/dev/null
  elif iw dev wlan0 get power_save 2>/dev/null | grep -q "Power save: on"; then
    iw dev wlan0 set power_save off 2>/dev/null
  fi

  recover_bt_if_stuck

  # Live telemetry export
  cur_epp=$(cat /sys/devices/system/cpu/cpu0/cpufreq/energy_performance_preference 2>/dev/null | tr -d ' \r\n')
  cur_gov=$(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2>/dev/null | tr -d ' \r\n')
  cur_freq_khz=$(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq 2>/dev/null | tr -d ' \r\n')
  cur_max_khz=$(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq 2>/dev/null | tr -d ' \r\n')
  cur_freq_mhz=$(( ${cur_freq_khz:-0} / 1000 ))
  cap_freq_mhz=$(( ${cur_max_khz:-0} / 1000 ))
  max_freq_mhz=0
  sum_freq_mhz=0
  cnt_cores=0
  for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq; do
    fk=$(cat "$f" 2>/dev/null | tr -d ' \r\n')
    fm=$(( ${fk:-0} / 1000 ))
    if [ "$fm" -gt 0 ] 2>/dev/null; then
      sum_freq_mhz=$(( sum_freq_mhz + fm ))
      cnt_cores=$(( cnt_cores + 1 ))
      [ "$fm" -gt "$max_freq_mhz" ] 2>/dev/null && max_freq_mhz=$fm
    fi
  done
  if [ "$cnt_cores" -gt 0 ]; then
    avg_freq_mhz=$(( sum_freq_mhz / cnt_cores ))
  else
    avg_freq_mhz=$cur_freq_mhz
  fi
  bat_cap=$(cat /sys/class/power_supply/BAT*/capacity 2>/dev/null | head -n 1 | tr -d ' \r\n')
  bat_stat=$(cat /sys/class/power_supply/BAT*/status 2>/dev/null | head -n 1 | tr -d ' \r\n')

  for pkg_dir in /data/user/10/com.gbos.surfacepower /data/user/0/com.gbos.surfacepower; do
    app_dir="$pkg_dir/files"
    [ -d "$app_dir" ] || continue
    owner=$(stat -c "%u:%g" "$pkg_dir" 2>/dev/null)
    stat_tmp="$app_dir/status.prop.tmp"
    stat_file="$app_dir/status.prop"
    cat << EOF_STAT > "$stat_tmp" 2>/dev/null
active_profile=$active_profile
applied_epp=$cur_epp
governor=$cur_gov
cpu0_freq_mhz=$avg_freq_mhz
max_core_freq_mhz=$max_freq_mhz
scaling_max_freq_mhz=$cap_freq_mhz
lid_state=$lid_state
sleep_guard=$guard_mode
battery_capacity=${bat_cap:-100}
battery_status=${bat_stat:-Unknown}
EOF_STAT
    [ -n "$owner" ] && chown "$owner" "$stat_tmp" 2>/dev/null
    chcon --reference="$pkg_dir" "$stat_tmp" 2>/dev/null
    chmod 0666 "$stat_tmp" 2>/dev/null
    mv -f "$stat_tmp" "$stat_file" 2>/dev/null
  done

  sleep 2
done
