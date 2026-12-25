#!/system/bin/sh
# VR Mods Hub: shell-authorized game-lifetime profiles. No network or boot hook.
# Journal survives app/transport death. It is scoped to the current boot.
DIR=/data/local/tmp/vrmods-hub
SCRIPT=$DIR/boost-watch.sh
PID=$DIR/watcher.pid
JOURNAL=$DIR/journal
STATE=$DIR/state
CPU=debug.oculus.cpuLevel
GPU=debug.oculus.gpuLevel
umask 077

level_ok() { case "$1" in ''|[0-9]|[0-9][0-9]) return 0;; *) return 1;; esac; }
own_pid() {
  case "$1" in ''|*[!0-9]*) return 1;; esac
  case "$(tr '\000' ' ' 2>/dev/null < /proc/$1/cmdline)" in *"$SCRIPT run "*) return 0;; *) return 1;; esac
}
# The hottest CPU sensor in whole degrees, from a thermalservice dump on stdin.
cpu_max() {
  sed -n '/Current temperatures from HAL/,/Current cooling devices/p' |
    awk -F'[=,]' '/mName=cpu/ {if ($2+0>m) m=$2+0} END {if (m>0) printf "%d", m}'
}
# GTA IV without a fixed level: GPU 7 / CPU 8 on battery, GPU 7 / CPU 5 on the charger. It steps down before the
# system's own thermal limits (a lower display rate) would start, and comes back a few degrees below.
gta4_auto() {
  charger=0; dumpsys -t 2 battery 2>/dev/null | grep 'AC powered: true' >/dev/null && charger=1
  heat=$(printf '%s\n' "$1" | cpu_max)
  case "$heat" in ''|*[!0-9]*) heat=;; esac
  if [ -n "$heat" ]; then
    if [ "$heat" -ge 90 ]; then gta4_step=0
    elif [ "$charger" = 1 ]; then [ "$heat" -lt 86 ] && gta4_step=7
    elif [ "$heat" -ge 88 ]; then [ "$gta4_step" = 7 ] && gta4_step=6
    elif [ "$heat" -lt 84 ]; then case "$gta4_step" in 0) gta4_step=6;; *) gta4_step=7;; esac; fi
  fi
  case "$gta4_step" in
    7) want_gpu=7; if [ "$charger" = 1 ]; then want_cpu=5; else want_cpu=8; fi;;
    6) [ "$charger" = 1 ] || want_gpu=6;;
  esac
}
old_rdr_pid() {
  p=$(cat /data/local/tmp/rdrvr_boost.pid 2>/dev/null)
  case "$p" in ''|*[!0-9]*) return 1;; esac
  case "$(tr '\000' ' ' 2>/dev/null < /proc/$p/cmdline)" in *'/data/local/tmp/rdrvr_boost.sh run'*) echo "$p"; return 0;; esac
  return 1
}
state() { printf 'state=%s\npackage=%s\nprofile=%s\n' "$1" "$package" "$profile" > "$STATE.next"; mv "$STATE.next" "$STATE"; }
write_journal() {
  printf '%s|%s|%s|%s|%s|%s|%s\n' "$boot" "$original_cpu" "$original_gpu" "$owned_cpu" "$owned_gpu" "$active_cpu" "$active_gpu" > "$JOURNAL.next" && mv "$JOURNAL.next" "$JOURNAL"
}
load_journal() {
  [ -f "$JOURNAL" ] || return 1
  IFS='|' read -r boot original_cpu original_gpu owned_cpu owned_gpu active_cpu active_gpu < "$JOURNAL"
  [ "$boot" = "$(cat /proc/sys/kernel/random/boot_id)" ] || { rm -f "$JOURNAL"; return 1; }
  level_ok "$original_cpu" && level_ok "$original_gpu" && level_ok "$owned_cpu" && level_ok "$owned_gpu" || return 2
  case "$active_cpu:$active_gpu" in 0:0|0:1|1:0|1:1) return 0;; *) return 2;; esac
}
restore_settings() {
  failed=0
  if [ "$active_cpu" = 1 ]; then
    current=$(getprop "$CPU")
    if [ "$current" = "$owned_cpu" ]; then
      setprop "$CPU" "$original_cpu" 2>/dev/null
      [ "$(getprop "$CPU")" = "$original_cpu" ] || failed=1
    fi
    [ "$failed" = 0 ] && active_cpu=0
  fi
  if [ "$active_gpu" = 1 ]; then
    current=$(getprop "$GPU")
    if [ "$current" = "$owned_gpu" ]; then
      setprop "$GPU" "$original_gpu" 2>/dev/null
      [ "$(getprop "$GPU")" = "$original_gpu" ] || failed=1
    fi
    [ "$failed" = 0 ] && active_gpu=0
  fi
  write_journal || failed=1
  [ "$failed" = 0 ]
}
finish() {
  trap - TERM INT HUP
  if restore_settings; then rm -f "$JOURNAL"; state "$1"; else state restore_failed; fi
  if [ -n "$heartbeat" ] && [ "$(getprop "$beat_prop")" = "$heartbeat" ]; then setprop "$beat_prop" ''; fi
  [ "$(cat "$PID" 2>/dev/null)" = "$$" ] && rm -f "$PID"
  exit 0
}
stop_current() {
  previous=$(cat "$PID" 2>/dev/null)
  if own_pid "$previous"; then
    kill "$previous" 2>/dev/null
    n=0
    while own_pid "$previous" && [ "$n" -lt 6 ]; do sleep 1; n=$((n+1)); done
    own_pid "$previous" && { echo VRH_STOP_FAILED; return 1; }
  fi
  if [ -f "$JOURNAL" ]; then
    load_journal; loaded=$?
    if [ "$loaded" = 0 ]; then restore_settings || { echo VRH_RESTORE_FAILED; return 1; }; rm -f "$JOURNAL"
    elif [ "$loaded" = 2 ]; then echo VRH_JOURNAL_INVALID; return 1; fi
  fi
  echo VRH_STOPPED
}
run() {
  package=$2; profile=$3
  case "$package" in com.miamivr.quest|com.rockstargames.gtasa|io.github.hpvr.quest|io.github.gt2pc.quest|com.rrjb.vr|com.rockstargames.rdr|com.netflix.NGP.Kamo|com.sf2.vr|io.github.gta4.quest) ;; *) exit 2;; esac
  case "$profile" in balanced|high) ;; rdr) case "$package" in com.rockstargames.rdr|com.netflix.NGP.Kamo) ;; *) exit 2;; esac;;
    gta4) [ "$package" = io.github.gta4.quest ] || exit 2;; *) exit 2;; esac
  [ -n "$(old_rdr_pid)" ] && { state legacy_rdr_active; exit 2; }
  [ -f "$JOURNAL" ] && { state journal_pending; exit 2; }
  boot=$(cat /proc/sys/kernel/random/boot_id)
  original_cpu=$(getprop "$CPU"); original_gpu=$(getprop "$GPU")
  level_ok "$original_cpu" && level_ok "$original_gpu" || { state invalid_levels; exit 2; }
  active_cpu=0; active_gpu=0; owned_cpu=; owned_gpu=; heartbeat=; beat_prop=debug.rdrvr.boostd
  [ "$profile" = gta4 ] && beat_prop=debug.gta4.boostd
  write_journal || { state journal_failed; exit 2; }
  echo $$ > "$PID"
  trap 'finish stopped' TERM INT HUP
  state waiting
  seen=0; launch_deadline=$(($(date +%s)+45)); idle_since=0; gta4_step=7
  while [ "$(cat "$PID" 2>/dev/null)" = "$$" ]; do
    now=$(date +%s)
    [ -n "$(old_rdr_pid)" ] && finish legacy_rdr_active
    # GTA IV runs its engine in a second process; the first one holds the setup screen.
    if ! pidof "$package" >/dev/null 2>&1 && ! { [ "$profile" = gta4 ] && pidof "$package:game" >/dev/null 2>&1; }; then
      [ "$seen" = 1 ] && finish exited
      [ "$now" -ge "$launch_deadline" ] && finish launch_timeout
      sleep 1; continue
    fi
    seen=1; want_cpu=$original_cpu; want_gpu=$original_gpu; phase=paused
    heat_dump=$(dumpsys -t 2 thermalservice 2>/dev/null)
    thermal=$(printf '%s\n' "$heat_dump" | sed -n 's/.*Thermal Status: *\([0-9]\).*/\1/p' | head -n 1)
    if [ "$profile" = rdr ]; then
      request=$(head -c 3 "/sdcard/Android/data/$package/files/rdrvr/boost.req" 2>/dev/null | tr -d '\r\n')
      case "$request" in 6) want_gpu=6; phase=active;; 7) want_cpu=8; want_gpu=7; phase=active;; esac
      heartbeat=$now; setprop "$beat_prop" "$heartbeat"
    elif [ "$profile" = gta4 ]; then
      # The first start copies and unpacks the disc for several minutes: no levels, but the helper stays.
      idle_since=0
      if pidof "$package:game" >/dev/null 2>&1; then
        phase=active
        # The game's welcome window tells the player whether a helper runs, also while a hot headset has no levels.
        heartbeat=$now; setprop "$beat_prop" "$heartbeat"
        case "$(head -c 3 "/sdcard/Android/data/$package/files/boost.txt" 2>/dev/null | tr -dc '0-9')" in
          0) ;; 6) want_gpu=6;; 7) want_cpu=8; want_gpu=7;; *) gta4_auto "$heat_dump";;
        esac
      fi
    elif dumpsys -t 2 activity activities 2>/dev/null | grep -E 'Resumed:|ResumedActivity:|mResumedActivity:|topResumedActivity=' | grep -F "$package/" >/dev/null; then
      if [ "$profile" = balanced ]; then want_cpu=4; want_gpu=3; else want_cpu=5; want_gpu=5; fi
      phase=active
    fi
    # Horizon OS can leave an Activity RESUMED while the headset is asleep.
    # Unknown power state also pauses; a stale game request must not keep boost.
    wake=$(dumpsys -t 2 power 2>/dev/null | sed -n 's/.*mWakefulness=\([A-Za-z]*\).*/\1/p' | head -n 1)
    if [ "$wake" != Awake ]; then want_cpu=$original_cpu; want_gpu=$original_gpu; phase=paused; fi
    case "$thermal" in 2|3|4|5|6) want_cpu=$original_cpu; want_gpu=$original_gpu; phase=thermal_pause;; esac
    if [ "$phase" = active ]; then idle_since=0
    else [ "$idle_since" = 0 ] && idle_since=$now; [ $((now-idle_since)) -gt 600 ] && finish idle_timeout; fi
    current_cpu=$(getprop "$CPU"); current_gpu=$(getprop "$GPU")
    if [ "$active_cpu" = 1 ]; then [ "$current_cpu" = "$owned_cpu" ] || finish external_change
    else [ "$current_cpu" = "$original_cpu" ] || finish external_change; fi
    if [ "$active_gpu" = 1 ]; then [ "$current_gpu" = "$owned_gpu" ] || finish external_change
    else [ "$current_gpu" = "$original_gpu" ] || finish external_change; fi
    if [ "$current_cpu" != "$want_cpu" ] || [ "$current_gpu" != "$want_gpu" ]; then
      restore_settings || finish restore_failed
      # Compare again after restoration before taking ownership of new values.
      [ "$(getprop "$CPU")" = "$original_cpu" ] && [ "$(getprop "$GPU")" = "$original_gpu" ] || finish external_change
      owned_cpu=$want_cpu; owned_gpu=$want_gpu
      active_cpu=0; active_gpu=0
      [ "$want_cpu" != "$original_cpu" ] && active_cpu=1
      [ "$want_gpu" != "$original_gpu" ] && active_gpu=1
      write_journal || finish journal_failed
      [ "$active_cpu" = 0 ] || setprop "$CPU" "$want_cpu"
      [ "$active_gpu" = 0 ] || setprop "$GPU" "$want_gpu"
      [ "$(getprop "$CPU")" = "$want_cpu" ] && [ "$(getprop "$GPU")" = "$want_gpu" ] || finish apply_failed
    fi
    state "$phase"
    sleep 2
  done
  finish replaced
}

case "$1" in
  run) run "$@";;
  start)
    stop_current >/dev/null || { echo VRH_STOP_FAILED; exit 1; }
    [ -n "$(old_rdr_pid)" ] && { echo VRH_LEGACY_RDR; exit 1; }
    rm -f "$STATE"
    setsid nohup sh "$SCRIPT" run "$2" "$3" >/dev/null 2>&1 </dev/null &
    n=0; while [ ! -f "$STATE" ] && [ "$n" -lt 3 ]; do sleep 1; n=$((n+1)); done
    cat "$STATE" 2>/dev/null
    own_pid "$(cat "$PID" 2>/dev/null)" && echo VRH_STARTED;;
  stop) stop_current;;
  status)
    cat "$STATE" 2>/dev/null
    if own_pid "$(cat "$PID" 2>/dev/null)"; then echo running=1; else echo running=0; fi
    [ -f "$JOURNAL" ] && echo journal=1 || echo journal=0
    [ -n "$(old_rdr_pid)" ] && echo legacyRdr=1 || echo legacyRdr=0;;
  migrate-rdr)
    old=$(old_rdr_pid)
    if [ -z "$old" ]; then echo VRH_NO_LEGACY_RDR; exit 0; fi
    # Invoking the known helper's stop path lets its own cleanup run.
    [ -f /data/local/tmp/rdrvr_boost.sh ] || { echo VRH_LEGACY_UNKNOWN; exit 1; }
    sh /data/local/tmp/rdrvr_boost.sh stop >/dev/null 2>&1
    [ -z "$(old_rdr_pid)" ] && echo VRH_MIGRATED || echo VRH_MIGRATION_FAILED;;
  *) exit 2;;
esac
