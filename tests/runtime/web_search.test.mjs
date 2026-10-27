import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { parseArgs } from '../../agent/.agents/skills/web-search/scripts/search.mjs';

const cli = fileURLToPath(new URL('../../agent/.agents/skills/web-search/scripts/search.mjs', import.meta.url));

async function run(args, socketPath = '') {
  const child = spawn(process.execPath, [cli, ...args], {
    env: { ...process.env, PHONE_SOCKET: socketPath, PHONE_OWNER: 'search-conversation' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  const [code] = await once(child, 'close');
  return { code, stdout, stderr };
}

test('search CLI sends the exact query to the app with its conversation owner', async t => {
  const socketPath = process.platform === 'win32' ? `\\\\.\\pipe\\mybot-search-${randomUUID()}` : path.join(os.tmpdir(), `search-${randomUUID()}.sock`);
  const received = [];
  const result = [{ title: 'Source', url: 'https://example.com', summary: 'A summary' }];
  const server = net.createServer(socket => {
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      if (!input.includes('\n')) return;
      const payload = JSON.parse(input.split('\n')[0]);
      received.push(payload);
      socket.end(JSON.stringify(payload.args.query === 'fail'
        ? { id: payload.id, ok: false, error: { code: 'search_failed', message: 'Search failed.' } }
        : { id: payload.id, ok: true, result }) + '\n');
    });
  });
  server.listen(socketPath);
  await once(server, 'listening');
  t.after(() => new Promise(resolve => server.close(resolve)));
  const query = '"quoted" \u65e5\u672c\u8a9e \u{1f600} $(echo injected)';
  const response = await run([query], socketPath);
  assert.equal(response.code, 0, response.stdout);
  assert.equal(response.stderr, '');
  assert.deepEqual(JSON.parse(response.stdout).result, result);
  assert.equal(received[0].command, 'search');
  assert.equal(received[0].owner, 'search-conversation');
  assert.deepEqual(received[0].args, { query });
  assert.equal(received[0].timeoutMs, 120000);
  const failed = await run(['fail'], socketPath);
  assert.equal(failed.code, 1);
  assert.equal(JSON.parse(failed.stdout).error.code, 'search_failed');
});

test('search CLI validates arguments before attempting a connection', async () => {
  for (const args of [[], [''], ['   '], ['one', 'two'], ['\u{1f600}'.repeat(129)]]) {
    assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' });
  }
  assert.equal(parseArgs(['\u{1f600}'.repeat(128)]).args.query.length, 256);
  const invalid = await run([]);
  assert.equal(invalid.code, 2);
  assert.equal(JSON.parse(invalid.stdout).error.code, 'INVALID_ARGUMENT');
  const missingApp = await run(['query']);
  assert.equal(missingApp.code, 1);
  assert.equal(JSON.parse(missingApp.stdout).error.code, 'UNAVAILABLE');
  const help = await run(['--help']);
  assert.equal(help.code, 0);
  assert.match(help.stdout, /search\.mjs/);
});
