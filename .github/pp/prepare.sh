set -euo pipefail
mkdir -p apks out; BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
for v in 2.6.0 2.10.1; do gh release download "v$v" -p "*.apk" -O "apks/1-resmi-$v.apk"; done
keytool -genkeypair -keystore t.jks -alias t -keyalg RSA -keysize 2048 -validity 1000 -storepass testtest -dname "CN=Test" 2>/dev/null
make() { # ad, "ESKİ=YENİ" çiftleri (aynı uzunlukta: Android bilinmeyen izni yok sayar)
  local out=$1; shift; rm -rf w; mkdir w; cp apks/1-resmi-2.10.1.apk w/a.apk
  (cd w && unzip -q a.apk AndroidManifest.xml && python3 - "$@" <<'P'
import sys
d=open('AndroidManifest.xml','rb').read()
for p in sys.argv[1:]:
    a,b=p.split('='); assert len(a)==len(b)
    n=0
    for e in ('utf-8','utf-16-le'):
        n+=d.count(a.encode(e)); d=d.replace(a.encode(e),b.encode(e))
    print(p,n); assert n
open('AndroidManifest.xml','wb').write(d)
P
  zip -q -d a.apk 'META-INF/CERT.*' 'META-INF/MANIFEST.MF'; zip -q a.apk AndroidManifest.xml)
  "$BT/zipalign" -P 16 -f 4 w/a.apk w/b.apk
  "$BT/apksigner" sign --ks t.jks --ks-pass pass:testtest --out "$out" w/b.apk
}
R=REQUEST_INSTALL_PACKAGES=REQUEST_INSTALL_PACKAGEX
U=UPDATE_PACKAGES_WITHOUT_USER_ACTION=UPDATE_PACKAGES_WITHOUT_USER_ACTIOX
Q=QUERY_ALL_PACKAGES=QUERY_ALL_PACKAGEX
make apks/2-kontrol-degismemis.apk
make apks/3-kurma-izinleri-yok.apk $R $U
make apks/4-yalniz-sessiz-guncelleme-yok.apk $U
make apks/5-kurma-ve-liste-izni-yok.apk $R $U $Q
ls -l apks
