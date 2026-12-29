timeout 300 adb wait-for-device; timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done'
for a in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $a 0; done
adb shell settings put global hide_error_dialogs 1; sleep 15; adb shell input keyevent 82; adb shell wm size; adb shell wm density
adb install debug.apk; adb install test.apk
for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do adb shell pm grant dev.skitracker android.permission.$p 2>/dev/null; done
timeout 900 adb shell am instrument -w -r dev.skitracker.test/androidx.test.runner.AndroidJUnitRunner > pics/instrument.txt 2>&1
grep -E "^(FAILURES|OK|Tests run)|test=|STATUS_CODE: -|Error|Exception|CompareUiTest.kt" pics/instrument.txt | uniq | tail -60
adb logcat -d | grep CMPTEST | cut -d: -f4-
adb pull /sdcard/Android/data/dev.skitracker/files/shots pics/ >/dev/null; mv pics/shots/* pics/; rmdir pics/shots
adb logcat -d -b crash | head -40
echo "=== cold start from another app's file"
adb pull /sdcard/Android/data/dev.skitracker/files/sam.frostbyte sam.frostbyte; adb shell mkdir -p /sdcard/Download; adb push sam.frostbyte /sdcard/Download/sam.frostbyte
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/sam.frostbyte >/dev/null; adb shell content call --uri content://media --method scan_file --arg /sdcard/Download/sam.frostbyte 2>/dev/null | head -1; sleep 4
ID=$(adb shell "content query --uri content://media/external/file --projection _id:_data:mime_type" | tr -d '\r' | grep 'sam.frostbyte' | tee /dev/stderr | head -1 | sed 's/.*_id=\([0-9]*\).*/\1/')
adb shell am force-stop dev.skitracker; adb shell am start -W -a android.intent.action.VIEW -d content://media/external/file/$ID -t application/octet-stream --grant-read-uri-permission -p dev.skitracker; sleep 9
adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | head -8; adb exec-out screencap -p > pics/70-cold.png
grep -q "^OK" pics/instrument.txt
