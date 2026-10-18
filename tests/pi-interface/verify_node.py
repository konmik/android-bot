import argparse
import json
import shlex
import subprocess
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", default="emulator-5554")
    parser.add_argument("--output", type=Path, default=Path(__file__).resolve().parents[2] / "androidApp/build/generated/pi-runtime")
    args = parser.parse_args()
    adb = ["adb", "-s", args.device]
    abi = subprocess.check_output(adb + ["shell", "getprop", "ro.product.cpu.abi"], text=True).strip()
    directory = "/data/local/tmp/mybot-node"
    subprocess.run(adb + ["push", str(args.output / "jniLibs" / abi) + "/.", directory], check=True)
    certificate = args.output / "assets/pi-runtime/node/cert.pem"
    subprocess.run(adb + ["push", str(certificate), directory + "/cert.pem"], check=True)
    script = args.output / "verify-node.cjs"
    script.write_text("""const assert = require('node:assert/strict');
const dns = require('node:dns/promises');
const https = require('node:https');
const crypto = require('node:crypto');
(async () => {
    assert.equal(process.platform, 'android');
    assert.equal(Buffer.from('chat \\u2713').toString(), 'chat \\u2713');
    assert.equal(crypto.createHash('sha256').update('pi').digest('hex').length, 64);
    const { address } = await dns.lookup('api.deepseek.com');
    const status = await new Promise((resolve, reject) => {
        const request = https.get('https://api.deepseek.com/models', response => {
            response.resume();
            resolve(response.statusCode);
        });
        request.setTimeout(20000, () => request.destroy(new Error('HTTPS timeout')));
        request.on('error', reject);
    });
    assert.equal(status, 401);
    console.log(JSON.stringify({ version: process.version, platform: process.platform, arch: process.arch, address, status }));
})().catch(error => { console.error(error); process.exitCode = 1; });
""", encoding="utf-8")
    subprocess.run(adb + ["push", str(script), directory + "/verify-node.cjs"], check=True)
    subprocess.run(adb + ["shell", "chmod", "755", directory + "/libnode_exec.so"], check=True)
    command = f"LD_LIBRARY_PATH={shlex.quote(directory)} NODE_EXTRA_CA_CERTS={shlex.quote(directory + '/cert.pem')} {shlex.quote(directory + '/libnode_exec.so')} {shlex.quote(directory + '/verify-node.cjs')}"
    result = subprocess.check_output(adb + ["shell", command], text=True)
    metadata = json.loads((args.output / "assets/pi-runtime/node/distribution.json").read_text(encoding="utf-8"))
    actual = json.loads(result)
    expected = "v" + metadata["distributions"][abi]["version"].split("-", 1)[0]
    if actual["version"] != expected:
        raise AssertionError(f"Expected {expected}, received {actual['version']}")
    print(result.strip())


if __name__ == "__main__":
    main()
