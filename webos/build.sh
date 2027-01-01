#!/bin/bash
set -eu
cd "$(dirname "$0")"
out="$PWD/DCT-Music-webOS-0.1.21.ipk"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
base=$tmp/data/usr/palm
mkdir -p "$base"/{applications,services,packages/com.dct.music} "$tmp/control"
cp -r app "$base/applications/com.dct.music"
cp -r svc "$base/services/com.dct.music.bridge"
echo '{"id":"com.dct.music","version":"0.1.21","app":"com.dct.music","services":["com.dct.music.bridge"]}' > "$base/packages/com.dct.music/packageinfo.json"
cd "$tmp"
cat >control/control <<END
Package: com.dct.music
Version: 0.1.21
Section: misc
Priority: optional
Architecture: all
Installed-Size: $(du -sk data|cut -f1)
Maintainer: DCT Music
Description: DCT Music standalone webOS development build
webOS-Package-Format-Version: 2
webOS-Packager-Version: 0.1.21
END
printf '2.0\n' >debian-binary
for f in control data; do tar --format=gnu --sort=name --mtime=@0 --owner=0 --group=0 -C "$f" -czf "$f.tar.gz" .; done
ar crD "$out" debian-binary control.tar.gz data.tar.gz
dpkg-deb -x "$out" extracted
diff -r extracted data
sha256sum "$out"
cd "$(dirname "$out")"
python3 - "$out" <<'PY'
import hashlib,json,sys,pathlib
ipk=pathlib.Path(sys.argv[1])
info=json.loads(pathlib.Path('app/appinfo.json').read_text())
v=info['version']
assert ipk.name==f'DCT-Music-webOS-{v}.ipk' and f"const current='{v}'" in pathlib.Path('app/updates.js').read_text()
h=hashlib.sha256(ipk.read_bytes()).hexdigest()
pathlib.Path('latest.json').write_text(json.dumps(dict(id=info['id'],version=v,sha256=h,notes=pathlib.Path('release-notes.txt').read_text().strip()),indent=2)+'\n')
pathlib.Path('SHA256SUMS').write_text(h+'  '+ipk.name+'\n')
PY
