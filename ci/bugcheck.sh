P=dev.skitracker; S=/data/data/$P/files/sessions
sh_() { adb shell "$@" | tr -d '\r'; }
say() { echo; echo "=== $*"; }
pid() { sh_ pidof $P; }
grant() { for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p 2>/dev/null; done; adb shell dumpsys deviceidle whitelist +$P >/dev/null; }
prefs() { adb shell am force-stop $P; adb shell "U=\$(stat -c %u /data/data/$P); mkdir -p /data/data/$P/shared_prefs; echo '<map>$1</map>' > /data/data/$P/shared_prefs/settings.xml; chown -R \$U:\$U /data/data/$P/shared_prefs; restorecon -R /data/data/$P/shared_prefs"; }
own_() { adb shell "chown -R \$(stat -c %u:%g /data/data/$P/files) $S; restorecon -R $S"; }
open_() { adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4; }
start() { open_; adb shell am start-foreground-service -n $P/.TrackingService >/dev/null; sleep 2; }
look() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; T=$(sh_ cat /sdcard/ui.xml | grep -oE '(text|content-desc)="[^"]+"' | cut -d'"' -f2 | tr '\n' '|'); echo "[$1] $T" | cut -c1-700; }
tap() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; XY=$(sh_ cat /sdcard/ui.xml | grep -oE "(text|content-desc)=\"$1\"[^>]*bounds=\"[^\"]+\"" | head -1 | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' '); set -- $XY; [ -n "$4" ] && { adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); echo "(tapped $1 $2 $3 $4, $(sh_ dumpsys window | grep mCurrentFocus | head -1))"; } || echo "(nothing to tap)"; sleep 3; }
crash() { adb logcat -d -b crash | grep -E "$P|Exception|Error|at dev" | head -${1:-8} | cut -c1-220; adb logcat -b crash -c; }
alive() { [ -n "$(pid)" ] && echo "app: running" || echo "app: DEAD"; }
seed() { # seed <hz> <how many> : days going back from yesterday
  M=$(( ($(date -u +%s) / 86400 - 1) * 86400 * 1000 + 15*3600000 )); FIRST=$(sed -n 2p kit/day$1/gps.csv | cut -d, -f1)
  adb shell "rm -rf $S/* /data/local/tmp/d; mkdir -p $S /data/local/tmp/d"; adb push kit/day$1/. /data/local/tmp/d/ >/dev/null
  cat > seed.sh <<X
i=0; while [ \$i -lt $2 ]; do ID=\$(( $M - i*86400000 )); O=\$(( ID - $FIRST )); D=$S/\$ID; mkdir -p \$D
for f in gps baro motion; do awk -F, -v o=\$O 'BEGIN{OFS=","} NR==1{print;next}{\$1=sprintf("%.0f",\$1+o);print}' /data/local/tmp/d/\$f.csv > \$D/\$f.csv; done
cp /data/local/tmp/d/pistes.json \$D/; echo t_ms > \$D/jumps.csv; i=\$((i+1)); done
X
  adb push seed.sh /data/local/tmp/ >/dev/null; adb shell sh /data/local/tmp/seed.sh; own_; }

timeout 300 adb wait-for-device; timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
adb root; sleep 3; adb wait-for-device; adb shell settings put global hide_error_dialogs 1; sleep 8; adb shell input keyevent 82
sleep 20; adb shell input keyevent 224; adb shell wm dismiss-keyguard; adb shell input keyevent 3
adb shell settings put system accelerometer_rotation 0; adb shell svc power stayon true; adb shell locksettings set-disabled true 2>/dev/null
adb install kit/app.apk; grant; adb shell "mkdir -p $S"; own_ 2>/dev/null
( i=0; while true; do i=$((i+1)); adb emu geo fix -105.94$((RANDOM%10)) 39.60$((RANDOM%10)) $((3000-i%500)) >/dev/null 2>&1; adb emu sensor set acceleration $((RANDOM%5)).$RANDOM:$((RANDOM%5)).$RANDOM:9.$RANDOM >/dev/null 2>&1; sleep 0.4; done ) & FEED=$!
echo "heap limit: $(sh_ getprop dalvik.vm.heapgrowthlimit) / $(sh_ getprop dalvik.vm.heapsize)"

ev() { adb logcat -d -b events | grep -E 'wm_relaunch|wm_on_create|wm_create_activity|am_crash|am_proc_died|configuration_changed' | grep -E "$P|configuration" | cut -c1-200 | tail -8; adb logcat -b events -c; }
case $SC in
turn)
sleep 60; adb shell settings put system user_rotation 0; seed 1 1; open_; ev
say "open the editor"; tap Days; look days | cut -c1-120; ev; adb shell input tap 500 500; sleep 5; look day | cut -c1-120
for k in 1 2 3 4 5; do echo "$T" | grep -q 'Edit segments' && break; adb shell input swipe 500 1600 500 1000 300; sleep 1; look day >/dev/null; done; ev; tap 'Edit segments'; for k in 1 2 3; do sleep 3; look "editor $k" | cut -c1-160; done; ev
say "turn it"; adb shell settings put system user_rotation 1; sleep 6; look sideways | cut -c1-160; ev; adb shell settings put system user_rotation 0; sleep 5; look upright | cut -c1-160
say "dark mode"; tap Season; look season | cut -c1-120; adb shell cmd uimode night yes; sleep 5; look "after dark mode" | cut -c1-120; ev
say "raw switch while recording"; adb shell cmd uimode night no; prefs ''; start; sleep 5; tap Settings; adb shell input swipe 500 1500 500 700 300; sleep 1; adb shell uiautomator dump /sdcard/ui.xml >/dev/null; B=$(sh_ cat /sdcard/ui.xml | tr '>' '\n' | grep 'checkable="true"' | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' '); echo "switches at $B"; look settings | cut -c1-500; tap 'Raw sensor log'; set -- $B; [ -n "$4" ] && adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); sleep 2; sh_ cat /data/data/$P/shared_prefs/settings.xml; tap Record; sleep 12; look "record page" | cut -c1-200; sh_ "ls $S/*/*.gz $S/*/part-*/*.gz" ;;
full)
say "phone completely full while recording"
prefs '<boolean name="raw_log" value="true" />'; start; sleep 25; X=$(pid)
F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-20*1024)*1024 )) /data/local/tmp/fill; adb shell "dd if=/dev/zero of=/data/local/tmp/fill2 bs=65536 2>/dev/null"; adb shell "dd if=/dev/zero of=/data/local/tmp/fill3 bs=4096 2>/dev/null"; sh_ df -k /data | tail -1
for k in $(seq 12); do echo "$((k*20)) s: pid '$(pid)' motion lines $(sh_ "cat $S/*/motion.csv | wc -l") gps $(sh_ "cat $S/*/gps.csv | wc -l")"; [ -z "$(pid)" ] && break; sleep 20; done
sh_ dumpsys notification --noredact | grep -E 'android.text=' | head -3; adb logcat -d -b crash | grep -A14 "$P" | cut -c1-200 | head -30
adb shell rm -f /data/local/tmp/fill /data/local/tmp/fill2 /data/local/tmp/fill3; sleep 30; echo "room again: pid '$(pid)' motion lines $(sh_ "cat $S/*/motion.csv | wc -l")"; L=$(sh_ "tail -c 60 $S/*/baro.csv"); echo "end of baro: $L"; sh_ "awk -F, 'NR>2 && \$1-p>3000 {print \"hole of\", (\$1-p)/1000, \"s\"} {p=\$1}' $S/*/motion.csv | head -5" ;;
misc)
say "1. the app is killed while recording"
prefs '<boolean name="raw_log" value="true" />'; start; sleep 25; X=$(pid); echo "recording, pid $X"; sh_ "dumpsys activity services $P" | grep -E 'isForeground|TrackingService' | head -3
adb shell input keyevent 3; adb shell kill -9 $X; sleep 45; echo "45 s later: pid '$(pid)'"; sh_ "dumpsys activity services $P" | grep -c 'isForeground=true'
echo "notifications left: $(sh_ dumpsys notification --noredact | grep -c "pkg=$P")"
L1=$(sh_ "cat $S/*/gps.csv | wc -l"); sleep 10; L2=$(sh_ "cat $S/*/gps.csv | wc -l"); echo "gps lines $L1 -> $L2"
open_; look "opened again"
say "2. Location switched off while recording"
start; sleep 40; look before; adb shell cmd location set-location-enabled false; sleep 45; look "45 s after"; L1=$(sh_ "cat $S/*/part-*/gps.csv | wc -l"); sleep 10; echo "gps lines $L1 -> $(sh_ "cat $S/*/part-*/gps.csv | wc -l")"
sh_ dumpsys notification --noredact | grep -E 'android.text=' | head -4
adb shell cmd location set-location-enabled true; sleep 20; echo "back on: $(sh_ "cat $S/*/part-*/gps.csv | wc -l")"
adb shell am startservice -n $P/.TrackingService -a dev.skitracker.STOP >/dev/null; sleep 4
say "3. spoken cues"
sh_ pm list packages | grep -i tts; echo "engine: $(sh_ settings get secure tts_default_synth)"
prefs '<string name="audio_cues">VOICE</string>'; adb logcat -c; start; sleep 12; adb logcat -d | grep -iE 'TextToSpeech|TtsService|BLOCKED.*skitracker|AppsFilter.*skitracker' | head -8 | cut -c1-200
adb shell am startservice -n $P/.TrackingService -a dev.skitracker.STOP >/dev/null; sleep 4
say "4. phone completely full while recording"
adb logcat -b crash -c; prefs '<boolean name="raw_log" value="true" />'; start; sleep 25; X=$(pid)
F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-20*1024)*1024 )) /data/local/tmp/fill; adb shell "dd if=/dev/zero of=/data/local/tmp/fill2 bs=65536 2>/dev/null"; adb shell "dd if=/dev/zero of=/data/local/tmp/fill3 bs=512 2>/dev/null"; sh_ df -k /data | tail -1
sleep 40; echo "pid $X -> '$(pid)'"; crash 12; adb shell rm -f /data/local/tmp/fill /data/local/tmp/fill2 /data/local/tmp/fill3
adb shell am force-stop $P; open_; alive; look "after room was made" ;;
season*)
HZ=${SC#season}; wc -l kit/day$HZ/*.csv | tail -1
for n in $([ $HZ = 5 ] && echo 5 15 25 35 45 || echo 10 25 45 70 100); do
  say "$n days at $HZ Hz"; adb shell am force-stop $P; seed $HZ $n; echo "on the phone: $(sh_ du -sh $S | cut -f1)"; adb logcat -b crash -c
  open_; tap Season; t=0; while [ $t -lt 150 ] && [ -n "$(pid)" ]; do look season >/dev/null; echo "$T" | grep -q 'Loading' || break; sleep 3; t=$((t+4)); done; echo "opened after about $t s"; sleep 5
  if [ -z "$(pid)" ]; then echo "DIED at $n days"; crash 6; break; fi
  look season | cut -c1-200; sh_ dumpsys meminfo $P | grep -E 'Dalvik Heap|TOTAL PSS' | head -2
  for k in 1 2 3 4 5 6; do adb shell input swipe 500 1700 500 500 300; sleep 2; done; alive; [ -z "$(pid)" ] && { crash 6; break; }
done
say "the same with a recording running"
adb shell am force-stop $P; adb logcat -b crash -c; start; sleep 15; X=$(pid); tap Season; sleep 90; echo "pid $X -> '$(pid)'"; crash 4 ;;
other)
say "5. turning the phone sideways"
seed 1 1; open_; tap Days; look days | cut -c1-250; adb shell input tap 500 500; sleep 5; look day | cut -c1-200
for k in 1 2 3 4; do echo "$T" | grep -q 'Edit segments' && break; adb shell input swipe 500 1600 500 900 300; sleep 1; look day >/dev/null; done; tap 'Edit segments'; sleep 4; look editor | cut -c1-200
adb shell settings put system user_rotation 1; sleep 5; look "sideways" | cut -c1-250; adb shell settings put system user_rotation 0; sleep 4; look "upright again" | cut -c1-250
say "6. Android's own backup"
adb shell bmgr enable true; adb shell bmgr transport com.android.localtransport/.LocalTransport; adb shell settings put secure backup_local_transport_parameters 'is_encrypted=true' 
adb shell input keyevent 3; sleep 3; echo "one day without raw log: $(sh_ du -sk /data/data/$P/files | cut -f1) kB"; sh_ bmgr backupnow $P | tail -3
seed 1 5; open_; adb shell input keyevent 3; sleep 3; echo "5 days without raw log: $(sh_ du -sk /data/data/$P/files | cut -f1) kB"; sh_ bmgr backupnow $P | tail -3
seed 1 1; adb shell "dd if=/dev/urandom of=\$(ls -d $S/*)/raw.bin.gz bs=1048576 count=30 2>/dev/null"; own_; open_; adb shell input keyevent 3; sleep 3; echo "one day with a 30 MB raw log:"; sh_ bmgr backupnow $P | tail -3; adb logcat -d | grep -iE 'quota' | tail -4 | cut -c1-200
say "7. exporting and the raw switch while recording"
prefs ''; start; sleep 14; look rec | cut -c1-400; tap Settings; adb shell input swipe 500 1500 500 900 300; sleep 1; look settings | cut -c1-500
adb shell uiautomator dump /sdcard/ui.xml >/dev/null; B=$(sh_ cat /sdcard/ui.xml | tr '>' '\n' | grep 'checkable="true"' | head -1 | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' '); set -- $B; adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); sleep 2; sh_ cat /data/data/$P/shared_prefs/settings.xml | grep raw; tap Record; sleep 15; look "after switching raw on" | cut -c1-400; sh_ "ls $S/*/*.gz $S/*/part-*/*.gz" ;;
esac
kill $FEED; say "crashes left"; crash 20
