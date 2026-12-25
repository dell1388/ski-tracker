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

say "old version, then update over it"
adb install old.apk; grant; rawon; start; sleep 20
C0=$(cpu $(pid)); sleep 60; C1=$(cpu $(pid)); echo "0.16.0 cpu ticks in 60 s: $((C1-C0))"
stop; adb shell am force-stop $P
H=$(sh_ "cd $S && find . -type f | sort | xargs sha256sum"); echo "$H"
adb install -r new.apk; sh_ "dumpsys package $P | grep versionName"
ok "$(sh_ "cd $S && find . -type f | sort | xargs sha256sum")" "$H" "days untouched by the update"
yes_ "adb shell cat /data/data/$P/shared_prefs/settings.xml | grep -q raw_log" "settings kept"

say "record, look at screen, kill -9"
start; sleep 25; N=$(newest); echo "file: $N"; A=$(size $D/$N)
adb shell uiautomator dump /sdcard/ui.xml >/dev/null; sh_ cat /sdcard/ui.xml | grep -oE 'raw log on[^"]*'
sleep 15; B=$(size $D/$N); yes_ "[ $B -gt $A ]" "copy grows while recording ($A -> $B)"
C0=$(cpu $(pid)); sleep 60; C1=$(cpu $(pid)); echo "0.17.0 cpu ticks in 60 s: $((C1-C0))"
sh_ "for t in /proc/$(pid)/task/*; do echo \$(cat \$t/comm) \$(cut -d' ' -f14,15 \$t/stat); done" | grep -E 'safe-copy|ski-rec'
KT=$(sh_ date +%s); adb shell kill -9 $(pid); sleep 2
adb pull $D/$N kill.bin.gz >/dev/null; adb pull $S/$(nsess)/raw.bin.gz kill-own.bin.gz >/dev/null
ls -l kill*.gz; dec kill.bin.gz
LT=$(tail -n1 out/accel.csv | cut -c1-10); echo "lost at kill: $((KT-LT)) s"; yes_ "[ $((KT-LT)) -le 12 ]" "kill loses 12 s or less"
wc -l out/*.csv; sh_ "wc -l $S/$(nsess)/*.csv"

say "size known to file pickers after the app opens again"
adb shell content query --uri content://media/external_primary/downloads --projection _display_name:_size:mime_type:owner_package_name
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 6
Q=$(sh_ "content query --uri content://media/external_primary/downloads --projection _display_name:_size:mime_type"); echo "$Q"
yes_ "echo '$Q' | grep -q '_size=$(size $D/$N)'" "listed size is right"

say "clean stop"
adb shell am force-stop $P; start; sleep 40; stop; N=$(newest)
ok "$(sh_ "sha256sum < $D/$N")" "$(sh_ "sha256sum < $S/$(nsess)/raw.bin.gz")" "copy identical to the app's own"
adb pull $D/$N clean.bin.gz >/dev/null; gzip -t clean.bin.gz && echo "PASS whole gzip"; dec clean.bin.gz
Q=$(sh_ "content query --uri content://media/external_primary/downloads --projection _display_name:_size"); yes_ "echo '$Q' | grep -q '_size=$(size $D/$N)'" "listed size right after stop"

say "Android's media service crashes mid-recording"
start; sleep 20; N=$(newest); X=$(pid); A=$(size $D/$N)
MP=$(sh_ "ps -A -o PID,NAME | grep -E 'providers.media' "); echo "$MP"
echo "$MP" | awk '{print $1}' | while read m; do adb shell kill -9 $m </dev/null; done; sleep 25
ok "$(pid)" "$X" "recording process still alive"
for i in 1 2 3 4 5 6; do B=$(size $D/$N 2>/dev/null); [ -n "$B" ] && break; sleep 5; done
yes_ "[ ${B:-0} -gt $A ]" "copy still grows ($A -> $B)"
L1=$(sh_ "wc -l < $S/$(nsess)/motion.csv"); sleep 12; L2=$(sh_ "wc -l < $S/$(nsess)/motion.csv"); yes_ "[ $L2 -gt $L1 ]" "main recording goes on ($L1 -> $L2)"
stop

say "copy folder ripped away mid-recording"
start; sleep 15; X=$(pid); N=$(newest); adb shell rm -rf $D; sleep 25; ok "$(pid)" "$X" "still alive"
O=$S/$(nsess)/raw.bin.gz; A=$(size $O); sleep 12; B=$(size $O); yes_ "[ $B -gt $A ]" "own raw log goes on"; stop

say "phone fills up"
start; sleep 45; N=$(newest); X=$(pid); sh_ df -k /data | tail -1
F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-200*1024)*1024 )) /data/local/tmp/fill; sh_ df -k /data | tail -1
sleep 60; A=$(size $D/$N); sleep 15; B=$(size $D/$N); ok "$A" "$B" "copy stops under 300 MB free"
adb pull $D/$N full.bin.gz >/dev/null; dec full.bin.gz
O=$S/$(nsess)/raw.bin.gz; A=$(size $O); sleep 12; B=$(size $O); yes_ "[ $B -gt $A ]" "own raw log goes on"
adb shell fallocate -l $((130*1024*1024)) /data/local/tmp/fill2; sh_ df -k /data | tail -1; sleep 25
A=$(size $O); L1=$(sh_ "wc -l < $S/$(nsess)/motion.csv"); sleep 25; B=$(size $O); L2=$(sh_ "wc -l < $S/$(nsess)/motion.csv")
ok "$A" "$B" "raw log stops under 100 MB free"; yes_ "[ $L2 -gt $L1 ]" "main recording goes on ($L1 -> $L2)"; ok "$(pid)" "$X" "still alive"
stop; adb shell rm /data/local/tmp/fill /data/local/tmp/fill2

say "power cut"
start; sleep 75; N=$(newest); KT=$(sh_ date +%s); (timeout 5 adb shell "echo b > /proc/sysrq-trigger"); sleep 15; boot
adb pull $D/$N cut.bin.gz; adb pull $S/$(nsess)/raw.bin.gz cut-own.bin.gz; ls -l cut*.gz; dec cut.bin.gz
LT=$(tail -n1 out/accel.csv | cut -c1-10); echo "lost at power cut: $((KT-LT)) s"; yes_ "[ $((KT-LT)) -le 45 ]" "power cut loses 45 s or less"
echo "app's own file:"; dec cut-own.bin.gz; sh_ "wc -l $S/$(nsess)/*.csv"

say "clear data, uninstall"
H=$(sh_ "cd $D && sha256sum *"); adb shell pm clear $P; ok "$(sh_ "cd $D && sha256sum *")" "$H" "copies survive clearing data"
adb uninstall $P; sleep 5; ok "$(sh_ "cd $D && sha256sum *")" "$H" "copies survive uninstall"; sh_ "ls -l $D"
kill $FEED
say "crashes"; adb logcat -d -b crash | grep -A12 $P | head -40
