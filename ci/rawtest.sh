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
own() { sh_ "ls -d $S/*/ $S/*/part-*/ 2>/dev/null | sed 's#/\$##' | awk -F/ '{n=\$NF; sub(/part-/,\"\",n); print n, \$0}' | sort | tail -1 | cut -d\" \" -f2"; }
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
crash*)
[ $SC = crashold ] && adb install old.apk || adb install new.apk; grant; rawon; sh_ "dumpsys package $P | grep versionName"
for k in $(seq 10); do
adb logcat -c; start >/dev/null; sleep $((9+k%5)); X=$(pid)
sh_ "ps -A -o PID,NAME | grep -E 'providers.media|process.media' " | awk '{print $1}' | while read m; do adb shell kill -9 $m </dev/null; done; sleep 8
Y=$(pid); [ "$X" = "$Y" ] && echo "PASS crash $k" || { echo "FAIL crash $k $X $Y"; adb logcat -d | grep -E "$P|ActivityManager: Kill|has died" | head -12; }
stop; adb shell am force-stop $P; sleep 2; done ;;
modes)
adb install new.apk; grant; L=/data/media/0/Download/Frostbyte
for m in 1 2 3; do for early in 0 1; do
say "mode $m, looked at early: $early"; rawon
adb shell "sed -i 's#</map>#<int name=\"mode\" value=\"$m\" /></map>#' /data/data/$P/shared_prefs/settings.xml"
adb logcat -c; start; sleep 12; [ $early = 1 ] && sh_ "ls -l $D; su shell ls -l $D" >/dev/null
sleep 33; N=$(sh_ "ls $L | sort | tail -1"); adb logcat -d | grep RAWMODE | tail -1
echo "recording: disk $(size $L/$N) root $(size $D/$N) shell $(sh_ "su shell stat -c %s $D/$N") provider $(sh_ "content read --uri content://media/external_primary/file/$(sh_ "content query --uri content://media/external_primary/file --projection _id --where \"_display_name=\'$N\'\"" | grep -oE '[0-9]+$') | wc -c")"
if [ $early = 0 ]; then stop; else adb shell kill -9 $(pid); sleep 3; fi
echo "ended: disk $(size $L/$N) root $(size $D/$N) shell $(sh_ "su shell stat -c %s $D/$N")"
adb shell am force-stop $P; adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 5
echo "app opened again: disk $(size $L/$N) root $(size $D/$N) own $(size $(own)/raw.bin.gz)"
[ "$(size $L/$N)" = "$(size $D/$N)" ] && echo "PASS mode $m early $early" || echo "FAIL mode $m early $early"
done; done ;;
main)
say "old version, then update over it"
adb install old.apk; grant; rawon; start; sleep 20
C0=$(cpu $(pid)); sleep 5; C1=$(cpu $(pid)); echo "0.16.0 cpu ticks in 60 s: $((C1-C0))"
stop; adb shell am force-stop $P
H=$(sh_ "cd $S && find . -type f | sort | xargs sha256sum"); echo "$H"
adb install -r new.apk; sh_ "dumpsys package $P | grep versionName"
ok "$(sh_ "cd $S && find . -type f | sort | xargs sha256sum")" "$H" "days untouched by the update"
yes_ "adb shell cat /data/data/$P/shared_prefs/settings.xml | grep -q raw_log" "settings kept"

say "record, look at screen, kill -9"
start; sleep 25; N=$(newest); echo "file: $N"; A=$(size $D/$N)
adb shell uiautomator dump /sdcard/ui.xml >/dev/null; sh_ cat /sdcard/ui.xml | grep -oE 'raw log on[^"]*'
sleep 15; B=$(size $D/$N); echo "on disk: $(size /data/media/0/Download/Frostbyte/$N)"; yes_ "[ $B -gt $A ]" "copy grows while recording ($A -> $B)"
C0=$(cpu $(pid)); sleep 5; C1=$(cpu $(pid)); echo "0.17.0 cpu ticks in 60 s: $((C1-C0))"
sh_ "for t in /proc/$(pid)/task/*; do echo \$(cat \$t/comm) \$(cut -d' ' -f14,15 \$t/stat); done" | grep -E 'safe-copy|ski-rec'
KT=$(sh_ date +%s); adb shell kill -9 $(pid); sleep 2
adb pull $D/$N kill.bin.gz >/dev/null; adb pull $(own)/raw.bin.gz kill-own.bin.gz >/dev/null
ls -l kill*.gz; dec kill.bin.gz
LT=$(tail -n1 out/accel.csv | cut -c1-10); echo "lost at kill: $((KT-LT)) s"; yes_ "[ $((KT-LT)) -le 12 ]" "kill loses 12 s or less"
wc -l out/*.csv; sh_ "wc -l $(own)/*.csv"

say "size known to file pickers after the app opens again"
adb shell content query --uri content://media/external_primary/downloads --projection _display_name:_size:mime_type:owner_package_name
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 6
Q=$(sh_ "content query --uri content://media/external_primary/downloads --projection _display_name:_size:mime_type"); echo "$Q"
yes_ "echo '$Q' | grep -q '_size=$(size $D/$N)'" "listed size is right"

say "clean stop"
adb shell am force-stop $P; start; sleep 40; stop; N=$(newest)
ok "$(sh_ "sha256sum < $D/$N")" "$(sh_ "sha256sum < $(own)/raw.bin.gz")" "copy identical to the app's own"
adb pull $D/$N clean.bin.gz >/dev/null; gzip -t clean.bin.gz && echo "PASS whole gzip"; dec clean.bin.gz
Q=$(sh_ "content query --uri content://media/external_primary/downloads --projection _display_name:_size"); yes_ "echo '$Q' | grep -q '_size=$(size $D/$N)'" "listed size right after stop"

ok "$(sh_ "sha256sum < /data/media/0/Download/Frostbyte/$N")" "$(sh_ "sha256sum < $D/$N")" "other apps see what is on the disk"
say "Android's media service crashes mid-recording"
start; sleep 20; N=$(newest); X=$(pid); A=$(size $D/$N)
MP=$(sh_ "ps -A -o PID,NAME | grep -E 'providers.media|process.media' "); echo "$MP"
echo "$MP" | awk '{print $1}' | while read m; do adb shell kill -9 $m </dev/null; done; sleep 30
ok "$(pid)" "$X" "recording process still alive"
sh_ "ls -la /proc/$(pid)/fd" | grep -i frostbyte-raw; for i in 1 2 3 4 5 6; do B=$(size $D/$N 2>/dev/null); [ -n "$B" ] && break; sleep 5; done
yes_ "[ ${B:-0} -gt $A ]" "copy still grows ($A -> $B)"
L1=$(sh_ "wc -l < $(own)/motion.csv"); sleep 12; L2=$(sh_ "wc -l < $(own)/motion.csv"); yes_ "[ $L2 -gt $L1 ]" "main recording goes on ($L1 -> $L2)"
echo "own: $(size $(own)/raw.bin.gz) copy: $(size $D/$N)"; stop; sleep 12
sh_ "ls -l $D | tail -3"; W=$(newest); ok "$(sh_ "sha256sum < $D/$W")" "$(sh_ "sha256sum < $(own)/raw.bin.gz")" "a whole copy exists after stopping"

say "copy folder ripped away mid-recording"
start; sleep 15; X=$(pid); N=$(newest); adb shell rm -rf $D; sleep 25; ok "$(pid)" "$X" "still alive"
O=$(own)/raw.bin.gz; A=$(size $O); sleep 12; B=$(size $O); yes_ "[ $B -gt $A ]" "own raw log goes on"; stop

;;
full)
adb install new.apk; grant; rawon
say "phone fills up"
start; sleep 45; N=$(newest); X=$(pid); sh_ df -k /data | tail -1
F=$(sh_ df -k /data | tail -1 | awk '{print $4}'); adb shell fallocate -l $(( (F-320*1024)*1024 )) /data/local/tmp/fill; sh_ df -k /data | tail -1
sleep 60; A=$(size $D/$N); sleep 15; B=$(size $D/$N); ok "$A" "$B" "copy stops under 400 MB free"
adb pull $D/$N full.bin.gz >/dev/null; dec full.bin.gz
O=$(own)/raw.bin.gz; A=$(size $O); sleep 12; B=$(size $O); echo "own raw $A -> $B"
adb shell fallocate -l $((90*1024*1024)) /data/local/tmp/fill2; sh_ df -k /data | tail -1; sleep 25
A=$(size $O); L1=$(sh_ "wc -l < $(own)/motion.csv"); sleep 25; B=$(size $O); L2=$(sh_ "wc -l < $(own)/motion.csv")
ok "$A" "$B" "raw log stops under 250 MB free"; yes_ "[ $L2 -gt $L1 ]" "main recording goes on ($L1 -> $L2)"; ok "$(pid)" "$X" "still alive"
stop; adb shell rm /data/local/tmp/fill /data/local/tmp/fill2

;;
power)
adb install new.apk; grant; rawon
say "power cut"
start; sleep 75; N=$(newest); KT=$(sh_ date +%s); (timeout 5 adb shell "echo b > /proc/sysrq-trigger"); sleep 15; boot
adb pull $D/$N cut.bin.gz; adb pull $(own)/raw.bin.gz cut-own.bin.gz; ls -l cut*.gz; dec cut.bin.gz
LT=$(tail -n1 out/accel.csv | cut -c1-10); echo "lost at power cut: $((KT-LT)) s"; yes_ "[ $((KT-LT)) -le 45 ]" "power cut loses 45 s or less"
echo "app's own file:"; dec cut-own.bin.gz; sh_ "wc -l $(own)/*.csv"

say "clear data, uninstall"
H=$(sh_ "cd $D && sha256sum *"); adb shell pm clear $P; ok "$(sh_ "cd $D && sha256sum *")" "$H" "copies survive clearing data"
adb uninstall $P; sleep 5; ok "$(sh_ "cd $D && sha256sum *")" "$H" "copies survive uninstall"; sh_ "ls -l $D"
;;
lifts)
kill $FEED; adb install new.apk; grant; adb shell am force-stop $P
HERE="39.603916 -105.953871"
( while true; do set -- $(cat here); adb emu geo fix $2 $1 2830 10 0 >/dev/null 2>&1; adb emu sensor set acceleration 0:0:9.81 >/dev/null 2>&1; sleep 0.5; done ) & FEED=$!
at() { echo "$1 $2" > here; }
look() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null; T=$(sh_ cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | cut -d'"' -f2 | tr '\n' '|'); echo "screen: $T"; }
LF=/data/data/$P/files/lifts.txt
say "real download from OpenStreetMap"
at $HERE; start; for i in $(seq 12); do sleep 10; sh_ "test -s $LF && echo yes" | grep -q yes && break; done
sh_ "head -3 $LF; wc -l $LF"; look
stop; adb shell am force-stop $P
say "no map, no signal"
adb shell "rm -f $LF; svc wifi disable; svc data disable; cmd connectivity airplane-mode enable" 2>/dev/null; sleep 3
start; sleep 75; look; yes_ "echo '$T' | grep -q 'no lift map yet'" "says no lift map"; yes_ "echo '$T' | grep -q 'Stopped'" "stays Stopped without a map"
stop; adb shell am force-stop $P
say "saved map, no signal"
printf '39.6,-106.0\n39.603916,-105.953871\n39.605838,-105.941368\n' > lifts.txt; adb push lifts.txt /data/local/tmp/ >/dev/null
adb shell "cp /data/local/tmp/lifts.txt $LF; chown \$(stat -c %u:%g /data/data/$P/files) $LF; restorecon $LF"
start; sleep 75; look; yes_ "echo '$T' | grep -q 'Lift line'" "line at a lift"; yes_ "echo '$T' | grep -q '2 lifts mapped'" "says lifts mapped"
stop; adb shell am force-stop $P; at 39.5985 -105.9560
start; sleep 75; look; yes_ "echo '$T' | grep -q 'Stopped' && ! echo '$T' | grep -q 'Lift line'" "just stopped 600 m from a lift"; stop
;;
esac
kill $FEED
say "crashes"; adb logcat -d -b crash | grep -A12 $P | head -40
