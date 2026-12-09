#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# 构建验证程序（不依赖 Gradle）。需要 openjdk@21 与 Android SDK build-tools 37 / platform 37。
set -e
cd "$(dirname "$0")"
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}; export PATH=$JAVA_HOME/bin:$PATH
SDK=${ANDROID_SDK:-/opt/homebrew/share/android-commandlinetools}
BT=$SDK/build-tools/37.0.0; AJ=$SDK/platforms/android-37.0/android.jar
rm -rf out && mkdir -p out/d out/p/classes out/p/dex
# 1) shell 守护进程 dex
javac -nowarn -source 11 -target 11 -cp $AJ -d out/d daemon/VdPoc.java
$BT/d8 --min-api 30 --lib $AJ --output out/d $(find out/d -name '*.class')
cp out/d/classes.dex out/vdpoc.dex
# 2) 探针 APK
$BT/aapt2 link -o out/p/base.apk -I $AJ --manifest probe/AndroidManifest.xml
javac -nowarn -source 11 -target 11 -cp $AJ -d out/p/classes $(find probe/src -name '*.java')
$BT/d8 --min-api 30 --lib $AJ --output out/p/dex $(find out/p/classes -name '*.class')
cp out/p/base.apk out/p/unsigned.apk && (cd out/p/dex && zip -q ../unsigned.apk classes.dex)
$BT/zipalign -f 4 out/p/unsigned.apk out/p/aligned.apk
$BT/apksigner sign --ks ~/.android/debug.keystore --ks-pass pass:android --key-pass pass:android --out out/probe.apk out/p/aligned.apk
echo "built: out/vdpoc.dex out/probe.apk"
