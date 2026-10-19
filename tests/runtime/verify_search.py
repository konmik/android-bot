import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import shlex
import subprocess
import time
import zipfile


SCRIPT = r"""const assert = require('node:assert/strict');
const { readFileSync, realpathSync, rmSync } = require('node:fs');
const { spawn } = require('node:child_process');
const { createHash } = require('node:crypto');
const readline = require('node:readline');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const env = Object.fromEntries(readFileSync(`/proc/${process.argv[2]}/environ`, 'utf8')
    .split('\0').filter(Boolean).map(entry => {
        const separator = entry.indexOf('=');
        return [entry.slice(0, separator), entry.slice(separator + 1)];
    }));
const key = env.DEEPSEEK_API_KEY;
assert.ok(key);
assert.ok(createHash('sha256').update(key).digest('hex') === process.argv[3], 'The agent must inherit the bundled development key');
assert.equal(realpathSync(path.join(env.HOME, 'runtime/bin/node')), path.join(env.LD_LIBRARY_PATH, 'libnode_exec.so'));
const skill = path.join(env.PI_PACKAGE_DIR, 'skills/web-search');
const state = path.join(env.TMPDIR, `verify-search-${process.pid}`);
const child = spawn(process.execPath, [
    path.join(env.PI_PACKAGE_DIR, 'dist/bundle/rpc-entry.js'),
    '--provider', 'deepseek', '--model', 'deepseek-chat',
    '--no-extensions', '--no-mcp', '--no-skills', '--skill', skill,
    '--no-prompt-templates', '--no-context-files', '--session-dir', state,
], { cwd: path.join(env.HOME, 'workspace'), env });
const pending = new Map();
const messages = [];
let settled = false;
let errors = '';
child.stderr.on('data', chunk => { errors += chunk; });
readline.createInterface({ input: child.stdout }).on('line', line => {
    const event = JSON.parse(line);
    if (event.type === 'message_end') messages.push(event.message);
    if (event.type === 'agent_settled') settled = true;
    if (event.type === 'response' && pending.has(event.id)) {
        pending.get(event.id)(event);
        pending.delete(event.id);
    }
});
function request(id, command) {
    return new Promise((resolve, reject) => {
        const timeout = setTimeout(() => {
            pending.delete(id);
            reject(new Error(`RPC timeout. ${errors.replaceAll(key, '[redacted]')}`));
        }, 60000);
        pending.set(id, response => { clearTimeout(timeout); resolve(response); });
        child.stdin.write(JSON.stringify({ id, ...command }) + '\n');
    });
}
(async () => {
    const commands = await request('commands', { type: 'get_commands' });
    assert.equal(commands.success, true);
    assert.ok(commands.data.commands.some(command => command.name === 'skill:web-search' && command.source === 'skill'));
    const search = await request('search', {
        type: 'bash', excludeFromContext: true,
        command: `bash '${skill}/search.sh' 'DeepSeek Search API documentation'`,
    });
    assert.equal(search.success, true);
    assert.equal(search.data.exitCode, 0, search.data.output.replaceAll(key, '[redacted]'));
    assert.ok(!search.data.output.includes(key), 'Search output must not contain the key');
    const results = JSON.parse(search.data.output);
    assert.ok(Array.isArray(results) && results.length > 0 && results.length <= 5);
    for (const result of results) {
        assert.deepEqual(Object.keys(result).sort(), ['summary', 'title', 'url']);
        assert.ok(result.title && /^https?:\/\//.test(result.url));
        assert.equal(typeof result.summary, 'string');
    }
    console.log(`PASS. Installed skill uses the inherited key and returns ${results.length} live DeepSeek results.`);
    if (process.argv.includes('--agent')) {
        const prompt = await request('prompt', {
            type: 'prompt',
            message: 'Use your web-search skill to search the web for DeepSeek Search API documentation. Reply briefly with one source URL.',
        });
        assert.equal(prompt.success, true);
        const deadline = Date.now() + 120000;
        while (!settled) {
            assert.ok(Date.now() < deadline, 'The agent did not finish its web search');
            await delay(100);
        }
        const searchCall = messages.flatMap(message => message.content ?? [])
            .find(part => part.type === 'toolCall' && part.name === 'bash' && part.arguments?.command?.includes('search.sh'));
        assert.ok(searchCall, 'The agent must invoke the bundled Bash helper');
        const result = messages.find(message => message.role === 'toolResult' && message.toolCallId === searchCall.id);
        assert.ok(result && !result.isError, 'The search tool call must succeed');
        const answer = messages.filter(message => message.role === 'assistant')
            .flatMap(message => message.content ?? []).filter(part => part.type === 'text').map(part => part.text).join('\n');
        assert.ok(/https?:\/\//.test(answer), 'The answer must cite a source URL');
        assert.ok(!JSON.stringify(messages).includes(key), 'The key must stay out of agent messages');
        console.log('PASS. DeepSeek discovers the skill, invokes its Bash helper, and answers with a source URL.');
    }
})().catch(error => {
    console.error(String(error).replaceAll(key, '[redacted]'));
    process.exitCode = 1;
}).finally(() => {
    child.kill();
    child.once('exit', () => rmSync(state, { recursive: true, force: true }));
});
"""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--device", default="emulator-5554")
    parser.add_argument("--agent", action="store_true")
    args = parser.parse_args()
    adb = ["adb", "-s", args.device]
    package = "com.zoffl.mybot"
    deadline = time.monotonic() + 30
    while True:
        app_pid = subprocess.run(adb + ["shell", "pidof", package], text=True, capture_output=True).stdout.strip()
        rows = subprocess.check_output(adb + ["shell", "ps", "-A", "-o", "PID,PPID,NAME"], text=True).splitlines()
        children = [row.split()[0] for row in rows[1:] if row.split()[1:] == [app_pid, "pi-rpc"]]
        if len(children) == 1:
            break
        if time.monotonic() >= deadline:
            raise AssertionError("Expected one running agent process")
        time.sleep(0.2)
    root = Path(__file__).resolve().parents[2]
    with zipfile.ZipFile(root / "androidApp/build/outputs/apk/debug/androidApp-debug.apk") as apk:
        key_hash = hashlib.sha256(json.loads(apk.read("assets/runtime/model.json"))["apiKey"].encode()).hexdigest()
    reports = root / "androidApp/build/reports/runtime-search"
    reports.mkdir(parents=True, exist_ok=True)
    script = reports / "verify-search.cjs"
    script.write_text(SCRIPT, encoding="utf-8")
    remote = "/data/local/tmp/app-verify-search.cjs"
    subprocess.run(adb + ["push", str(script), remote], check=True)
    native = subprocess.check_output(adb + ["shell", "run-as", package, "readlink", f"/proc/{children[0]}/exe"], text=True).strip()
    command = f"LD_LIBRARY_PATH={shlex.quote(str(PurePosixPath(native).parent))} {shlex.quote(native)} {remote} {children[0]} {key_hash}"
    if args.agent:
        command += " --agent"
    result = subprocess.run(adb + ["shell", "run-as", package, "sh", "-c", shlex.quote(command)], text=True, capture_output=True, timeout=210)
    (reports / "result.txt").write_text(result.stdout + result.stderr, encoding="utf-8")
    print(result.stdout + result.stderr, end="")
    result.check_returncode()


if __name__ == "__main__":
    main()
