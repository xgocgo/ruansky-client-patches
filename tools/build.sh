#!/usr/bin/env bash
# 一键构建两个修复包。用法：./build.sh <原包目录> <源码目录> <输出名> <versionCode>
# 原包目录需包含：app.apk（原始 APK）、x/AndroidManifest.xml（解包后的二进制清单）
set -e
SDK=${SDK:-/opt/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
KS=$(dirname "$0")/../keys/rkbot.jks

WORK=${1:?原始包目录}; SRC=${2:?源码目录}; OUT=${3:?输出 APK 名}; VC=${4:?versionCode}
cd "$WORK"
rm -rf build/classes build/dex; mkdir -p build/classes build/dex
javac -source 8 -target 8 -bootclasspath "$AJ" -encoding UTF-8 -d build/classes $(find "$SRC" -name '*.java')
$BT/d8 --min-api 21 --lib "$AJ" --output build/dex $(find build/classes -name '*.class')
python3 "$(dirname "$0")/axml_patch.py" x/AndroidManifest.xml build/AndroidManifest.xml "$VC"
python3 - "$VC" <<'PY'
import sys, zipfile
vc = int(sys.argv[1])
import os
mf = open('build/AndroidManifest.xml','rb').read()
zin = zipfile.ZipFile('app.apk'); zout = zipfile.ZipFile('build/unsigned.apk','w')
for i in zin.infolist():
    n = i.filename
    if n.startswith('META-INF/'): continue
    if n == 'classes.dex': d = open('build/dex/classes.dex','rb').read()
    elif n == 'AndroidManifest.xml': d = mf
    else: d = zin.read(n)
    zi = zipfile.ZipInfo(n, date_time=i.date_time); zi.compress_type = i.compress_type
    zi.external_attr = i.external_attr; zout.writestr(zi, d)
zout.close(); zin.close()
PY
$BT/zipalign -f -p 4 build/unsigned.apk build/aligned.apk
$BT/apksigner sign --ks "$KS" --ks-pass pass:rkbotpatch --key-pass pass:rkbotpatch \
  --ks-key-alias rkbot --v1-signing-enabled true --v2-signing-enabled true \
  --v3-signing-enabled true --out "$OUT" build/aligned.apk
$BT/apksigner verify "$OUT" && echo "[signed] $OUT"
