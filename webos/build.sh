#!/bin/bash
set -eu
cd "$(dirname "$0")"
out="$PWD/DCT-Music-webOS-0.1.10.ipk"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
base=$tmp/data/usr/palm
mkdir -p "$base"/{applications,services,packages/com.dct.music} "$tmp/control"
cp -r app "$base/applications/com.dct.music"
cp -r svc "$base/services/com.dct.music.bridge"
echo '{"id":"com.dct.music","version":"0.1.10","app":"com.dct.music","services":["com.dct.music.bridge"]}' > "$base/packages/com.dct.music/packageinfo.json"
cd "$tmp"
cat >control/control <<END
Package: com.dct.music
Version: 0.1.10
Section: misc
Priority: optional
Architecture: all
Installed-Size: $(du -sk data|cut -f1)
Maintainer: DCT Music
Description: DCT Music standalone webOS development build
webOS-Package-Format-Version: 2
webOS-Packager-Version: 0.1.10
END
printf '2.0\n' >debian-binary
for f in control data; do tar --format=gnu --sort=name --mtime=@0 --owner=0 --group=0 -C "$f" -czf "$f.tar.gz" .; done
ar crD "$out" debian-binary control.tar.gz data.tar.gz
dpkg-deb -x "$out" extracted
diff -r extracted data
sha256sum "$out"
