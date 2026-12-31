set -euo pipefail
mkdir -p apks out; BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
for v in 2.10.2 2.10.1; do gh release download "v$v" -p "*.apk" -O "apks/1-resmi-$v.apk"; done
sha256sum apks/*
