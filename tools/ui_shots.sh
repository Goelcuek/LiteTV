#!/usr/bin/env bash
# Runs inside the Android emulator job: installs the debug APK, switches on the
# liquid glass theme and records the phone home screen while it scrolls.
set -x
PKG=dev.litetv.debug
OUT=shots
mkdir -p $OUT
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n $PKG/dev.litetv.ui.MainActivity
sleep 6
adb shell am force-stop $PKG
printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n    <int name="theme" value="1" />\n</map>\n' > litetv.xml
adb push litetv.xml /data/local/tmp/litetv.xml
adb shell run-as $PKG mkdir -p shared_prefs
adb shell run-as $PKG cp /data/local/tmp/litetv.xml shared_prefs/litetv.xml
adb shell run-as $PKG ls -la shared_prefs
adb shell am start -W -n $PKG/dev.litetv.ui.MainActivity
sleep 30
adb exec-out screencap -p > $OUT/01_home.png
adb shell screenrecord --time-limit 12 --bit-rate 8000000 /sdcard/scroll.mp4 &
REC=$!
sleep 1
adb shell input swipe 540 1700 540 700 400
sleep 0.15; adb exec-out screencap -p > $OUT/02_flinging.png
sleep 2;    adb exec-out screencap -p > $OUT/03_after_up.png
adb shell input swipe 540 700 540 1700 400
sleep 0.15; adb exec-out screencap -p > $OUT/04_flinging_back.png
sleep 2;    adb exec-out screencap -p > $OUT/05_after_down.png
adb shell input swipe 540 1500 540 1300 1500
adb exec-out screencap -p > $OUT/06_slow_drag.png
wait $REC
adb pull /sdcard/scroll.mp4 $OUT/scroll.mp4
adb logcat -d -t 400 '*:W' > $OUT/logcat.txt
exit 0
