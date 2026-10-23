set -euo pipefail

for tool in "$@"; do
    command -v "$tool" >/dev/null
done

probe=$(mktemp -d /tmp/mybot-file-tools.XXXXXX)
trap 'rm -rf "$probe"' EXIT
cd "$probe"

mkdir 'files with spaces'
printf 'pear\napple\npear\n' > 'files with spaces/original.txt'
cp 'files with spaces/original.txt' copy.txt
mv copy.txt moved.txt
ln -s 'files with spaces/original.txt' linked.txt
cmp linked.txt moved.txt
test "$(readlink linked.txt)" = 'files with spaces/original.txt'
test "$(basename "$(realpath linked.txt)")" = original.txt
test "$(dirname "$(realpath linked.txt)")" = "$probe/files with spaces"
stat moved.txt >/dev/null
file moved.txt | grep -q 'text'
touch empty.txt
chmod 600 empty.txt
test "$(stat -c %a empty.txt)" = 600
mkdir disposable
rmdir disposable
rm empty.txt
test ! -e empty.txt
find 'files with spaces' -type f -print0 | xargs -0 cat | cmp - moved.txt
rg -l 'apple' 'files with spaces' | grep -q original.txt

sort moved.txt | uniq > sorted.txt
printf 'apple\npear\n' > expected.txt
cmp sorted.txt expected.txt
test "$(head -n 1 sorted.txt)" = apple
test "$(tail -n 1 sorted.txt)" = pear
test "$(wc -l < sorted.txt)" -eq 2
sed -i 's/pear/plum/g' moved.txt
awk '/plum/ { count++ } END { exit count != 2 }' moved.txt
printf 'a:1\nb:2\n' | cut -d: -f2 | tr '\n' ',' | grep -q '^1,2,$'
printf 'saved\n' | tee saved.txt | grep -q '^saved$'
test "$(cat saved.txt)" = saved

diff -u 'files with spaces/original.txt' moved.txt > change.diff || test "$?" -eq 1
cp 'files with spaces/original.txt' patched.txt
patch -s patched.txt change.diff
cmp patched.txt moved.txt
printf '{"value":"old","items":[1,2]}' | jq '.value = "new"' > data.json
test "$(jq -r '.value' data.json)" = new
node -e 'const fs = require("node:fs"); const p = "data.json"; const d = JSON.parse(fs.readFileSync(p, "utf8")); d.items.push(3); fs.writeFileSync(p, JSON.stringify(d));'
test "$(jq '.items | length' data.json)" -eq 3

test -s /etc/ssl/certs/ca-certificates.crt
node --input-type=module -e 'import https from "node:https"; await new Promise((resolve, reject) => { const request = https.get("https://registry.npmjs.org/", response => { if (response.statusCode !== 200) reject(new Error(`HTTP ${response.statusCode}`)); response.resume(); response.on("end", resolve); }); request.on("error", reject); request.setTimeout(30000, () => request.destroy(new Error("HTTPS timed out"))); });'
git -c http.sslVerify=true ls-remote https://github.com/termux/libandroid-shmem.git HEAD | grep -q 'HEAD'
git init -q repo
cp moved.txt repo/note.txt
(
    cd repo
    git add note.txt
    printf 'new line\n' >> note.txt
    git diff --check
    git diff > change.patch
    git checkout -- note.txt
    git apply change.patch
    git diff --numstat | grep -q '^1[[:space:]]'
    git status --porcelain | grep -q note.txt
)

tar -czf files.tar.gz patched.txt data.json
mkdir untarred
tar -xzf files.tar.gz -C untarred
cmp patched.txt untarred/patched.txt
zip -q files.zip patched.txt data.json
unzip -q files.zip -d unzipped
cmp data.json unzipped/data.json
printf 'round trip' | gzip | gunzip | grep -q '^round trip$'
printf 'round trip' | base64 | base64 -d | grep -q '^round trip$'
sha256sum patched.txt > checksums
sha256sum -c checksums >/dev/null
timeout 5 sh -c 'test "$(printf ready)" = ready'
printf 'FILE_TOOLS_OK\n'
