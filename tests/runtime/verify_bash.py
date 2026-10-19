import argparse
from pathlib import Path, PurePosixPath
import shlex
import subprocess
import time


SCRIPT = r"""const assert = require('node:assert/strict');
const { readFileSync, realpathSync, rmSync } = require('node:fs');
const { spawn } = require('node:child_process');
const { setTimeout: delay } = require('node:timers/promises');
const readline = require('node:readline');
const path = require('node:path');
const pid = process.argv[2];
const env = Object.fromEntries(readFileSync(`/proc/${pid}/environ`, 'utf8')
    .split('\0').filter(Boolean).map(entry => {
        const separator = entry.indexOf('=');
        return [entry.slice(0, separator), entry.slice(separator + 1)];
    }));
const native = env.LD_LIBRARY_PATH;
const home = env.HOME;
const bash = path.join(home, 'runtime/bin/bash');
assert.equal(realpathSync(bash), path.join(native, 'libbash_exec.so'));
assert.ok(env.PATH.split(':').includes(path.dirname(bash)));
assert.equal(env.SHELL, bash);
const state = path.join(home, 'cache', `verify-bash-${process.pid}`);
const child = spawn(path.join(native, 'libnode_exec.so'), [
    path.join(env.PI_PACKAGE_DIR, 'dist/bundle/rpc-entry.js'),
    '--provider', 'deepseek', '--model', 'deepseek-chat',
    '--no-extensions', '--no-mcp', '--no-skills', '--no-prompt-templates', '--no-context-files',
    '--session-dir', state,
], { cwd: path.join(home, 'workspace'), env });
let errors = '';
child.stderr.on('data', chunk => { errors += chunk; });
const pending = new Map();
const messages = [];
readline.createInterface({ input: child.stdout }).on('line', line => {
    try {
        const event = JSON.parse(line);
        if (event.type === 'message_end') messages.push(event.message);
        if (event.type === 'response' && pending.has(event.id)) {
            pending.get(event.id)(event);
            pending.delete(event.id);
        }
    } catch (error) {
        console.error(error);
        child.kill();
        process.exitCode = 1;
    }
});
function request(id, command) {
    return new Promise((resolve, reject) => {
        const timeout = setTimeout(() => reject(new Error(`RPC timeout. ${errors}`)), 20000);
        pending.set(id, response => { clearTimeout(timeout); resolve(response); });
        child.stdin.write(JSON.stringify({ id, ...command }) + '\n');
    });
}
(async () => {
    const state = await request('state', { type: 'get_state' });
    assert.equal(state.success, true, JSON.stringify(state));
    const result = await request('bash', {
        type: 'bash', excludeFromContext: true,
        command: "[[ -n $BASH_VERSION ]] || exit 91; values=(agent bash); printf '%s\\n' \"${values[*]}\"; bash -c '[[ -n $BASH_VERSION ]] && printf nested'; printf ' file' > .verify-bash; cat .verify-bash; rm .verify-bash; printf ' stderr' >&2",
    });
    assert.equal(result.success, true, JSON.stringify(result));
    assert.equal(result.data.exitCode, 0, JSON.stringify(result));
    assert.ok(result.data.output.includes('agent bash\nnested file'), JSON.stringify(result));
    assert.ok(result.data.output.includes(' stderr'), JSON.stringify(result));
    const failure = await request('failure', { type: 'bash', excludeFromContext: true, command: 'exit 7' });
    assert.equal(failure.success, true, JSON.stringify(failure));
    assert.equal(failure.data.exitCode, 7);
    console.log('PASS. Installed agent runs Bash arrays, nested Bash, workspace files, stderr, and exit codes.');
    if (process.argv.includes('--agent')) {
        const prompt = await request('prompt', {
            type: 'prompt',
            message: 'Use the bash tool to run this exact command, then stop. values=(AGENT BASH TOOL); printf "%s" "${values[*]}"',
        });
        assert.equal(prompt.success, true, JSON.stringify(prompt));
        const deadline = Date.now() + 60000;
        while (!messages.some(message => message.role === 'toolResult' && message.toolName === 'bash')) {
            assert.ok(Date.now() < deadline, 'The agent did not invoke the Bash tool');
            await delay(100);
        }
        const result = messages.find(message => message.role === 'toolResult' && message.toolName === 'bash');
        assert.equal(result.isError, false, JSON.stringify(result));
        assert.ok(result.content.some(part => part.type === 'text' && part.text.includes('AGENT BASH TOOL')), JSON.stringify(result));
        console.log('PASS. DeepSeek invoked the Bash tool and returned the Bash array output.');
    }
})().catch(error => {
    console.error(error);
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
    deadline = time.monotonic() + 20
    while True:
        app_pid = subprocess.run(adb + ["shell", "pidof", package], text=True, capture_output=True).stdout.strip()
        rows = subprocess.check_output(adb + ["shell", "ps", "-A", "-o", "PID,PPID,NAME"], text=True).splitlines()
        children = [row.split()[0] for row in rows[1:] if row.split()[1:] == [app_pid, "pi-rpc"]]
        if len(children) == 1:
            break
        if time.monotonic() >= deadline:
            raise AssertionError(f"Expected one running agent process, found {len(children)}")
        time.sleep(0.2)
    reports = Path(__file__).resolve().parents[2] / "androidApp/build/reports/runtime-bash"
    reports.mkdir(parents=True, exist_ok=True)
    script = reports / "verify-bash.cjs"
    script.write_text(SCRIPT, encoding="utf-8")
    remote = "/data/local/tmp/app-verify-bash.cjs"
    subprocess.run(adb + ["push", str(script), remote], check=True)
    native = subprocess.check_output(adb + ["shell", "run-as", package, "readlink", f"/proc/{children[0]}/exe"], text=True).strip()
    command = f"LD_LIBRARY_PATH={shlex.quote(str(PurePosixPath(native).parent))} {shlex.quote(native)} {remote} {children[0]}"
    if args.agent:
        command += " --agent"
    result = subprocess.run(adb + ["shell", "run-as", package, "sh", "-c", shlex.quote(command)], text=True, capture_output=True, timeout=100)
    (reports / "result.txt").write_text(result.stdout + result.stderr, encoding="utf-8")
    print(result.stdout + result.stderr, end="")
    result.check_returncode()


if __name__ == "__main__":
    main()
