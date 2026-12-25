P=dev.skitracker; S=/data/data/$P/files/sessions; D=/sdcard/Download/Frostbyte
sh_() { adb shell "$@" | tr -d '\r'; }
say() { echo; echo "=== $*"; }
ok() { if [ "$1" = "$2" ]; then echo "PASS $3"; else echo "FAIL $3: '$1' vs '$2'"; fi; }
yes_() { if eval "$1"; then echo "PASS $2"; else echo "FAIL $2 [$1]"; fi; }
boot() {
  timeout 300 adb wait-for-device; timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
  adb root; sleep 3; adb wait-for-device; adb shell settings put global hide_error_dialogs 1
  for i in $(seq 40); do adb shell ls /sdcard/Download >/dev/null 2>&1 && break; sleep 2; done; adb shell input keyevent 82; sleep 8; }
grant() { for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do adb shell pm grant $P android.permission.$p 2>/dev/null; done; adb shell appops set $P android:fine_location allow 2>/dev/null; }
rawon() { adb shell "am force-stop $P; U=\$(stat -c %u /data/data/$P); mkdir -p /data/data/$P/shared_prefs; echo '<map><boolean name=\"raw_log\" value=\"true\" /></map>' > /data/data/$P/shared_prefs/settings.xml; chown -R \$U:\$U /data/data/$P/shared_prefs; chmod 660 /data/data/$P/shared_prefs/settings.xml; restorecon -R /data/data/$P/shared_prefs"; }
start() { adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 3; adb shell am start-foreground-service -n $P/.TrackingService; }
stop() { adb shell am startservice -n $P/.TrackingService -a dev.skitracker.STOP >/dev/null; sleep 5; }
pid() { sh_ pidof $P; }
newest() { sh_ "ls -t $D | head -1"; }
nsess() { sh_ "ls $S | sort | tail -1"; }
size() { sh_ "stat -c %s $1"; }
dec() { rm -rf out; python3 -I tools/raw_to_csv.py "$1" out && tail -qn1 out/*.csv | cut -c1-60; }
cpu() { sh_ "cat /proc/$1/stat" | awk '{print $14+$15}'; }
boot
adb shell svc power stayon true; adb shell locksettings set-disabled true 2>/dev/null
# moving GPS and changing sensors
( i=0; while true; do i=$((i+1)); adb emu geo fix -105.94$((RANDOM%10)) 39.60$((RANDOM%10)) $((3000-i%500)) >/dev/null 2>&1
  adb emu sensor set acceleration $((RANDOM%5)).$RANDOM:$((RANDOM%5)).$RANDOM:9.$RANDOM >/dev/null 2>&1; adb emu sensor set gyroscope 0.$RANDOM:0.$RANDOM:0.$RANDOM >/dev/null 2>&1; sleep 0.3; done ) & FEED=$!

case $SC in
full-*)
A=new.apk; [ $SC = full-old ] && A=old.apk
adb install $A; grant; rawon; start; sleep 30; X=$(pid)
snap() { echo "$1 pid=$(pid) avail=$(sh_ df -k /data | tail -1 | awk '{print $4}')K $(sh_ "cd $S/$(nsess) && stat -c '%n=%s' * | tr '\n' ' '") copy=$(sh_ "cat $D/* 2>/dev/null | wc -c")"; }
snap before; sleep 15; snap before
F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb logcat -c
fillto() { F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-$1*1024)*1024 )) /data/local/tmp/fill$1; }
fillto 800; for i in 1 2 3; do sleep 12; snap at800; done
fillto 250; for i in 1 2 3 4; do sleep 12; snap at250; done
sh_ "debuggerd -b $(pid)" | grep -A14 -E 'ski-rec|safe-copy|"dev.skitracker"' | head -60
sh_ "dumpsys sensorservice" | grep -iE -A12 'active (sensors|connections)' | head -40
fillto 60;  for i in 1 2 3 4; do sleep 12; snap at60; done
adb logcat -d | grep -iE "skitracker|storage|ski-rec|sensorserv|AndroidRuntime" | tail -60
stop; adb shell rm /data/local/tmp/fill*; snap after ;;
media)
adb install new.apk; grant; rawon; start; sleep 25; N=$(newest); X=$(pid); A=$(size $D/$N)
sh_ "ps -A -o PID,NAME" | grep -E 'providers.media|process.media'
sh_ "ps -A -o PID,NAME" | grep -E 'providers.media|process.media' | awk '{print $1}' | while read m; do adb shell kill -9 $m </dev/null; done; sleep 25
ok "$(pid)" "$X" "recording process still alive"
for i in 1 2 3 4 5 6; do B=$(size $D/$N 2>/dev/null); [ -n "$B" ] && break; sleep 5; done
yes_ "[ ${B:-0} -gt $A ]" "copy still grows ($A -> $B)"
L1=$(sh_ "wc -l < $S/$(nsess)/motion.csv"); sleep 12; L2=$(sh_ "wc -l < $S/$(nsess)/motion.csv"); yes_ "[ $L2 -gt $L1 ]" "main recording goes on ($L1 -> $L2)"
stop; ok "$(sh_ "sha256sum < $D/$N")" "$(sh_ "sha256sum < $S/$(nsess)/raw.bin.gz")" "copy identical" ;;
esac
kill $FEED
say "crashes"; adb logcat -d -b crash | grep -A12 $P | head -40
