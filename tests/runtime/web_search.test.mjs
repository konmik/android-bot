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
const worker = `
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const input = JSON.parse(readFileSync(0, 'utf8'));
const { query, operation, configuration } = input;
const engine = configuration.engines[0];
assert.equal(operation, 'search');
assert.deepEqual(configuration.engines, [engine]);
assert.deepEqual(configuration.apiKeys, engine === 'paid' ? { paid: 'private-key' } : {});
assert.equal(Object.values(process.env).some(value => value.includes('private-key')), false);
if (query === 'fail') {
  process.stderr.write('private-key');
  process.stdout.write('private-key');
  process.exitCode = 1;
} else if (query === 'oversized') {
  process.stdout.write('x'.repeat(65_538));
} else {
  process.stdout.write(JSON.stringify([{ title: engine, url: 'https://example.com', summary: query }]));
}
`;

const preload = `
import assert from 'node:assert/strict';
import childProcess from 'node:child_process';
import { syncBuiltinESMExports } from 'node:module';
const { spawn } = childProcess;
childProcess.spawn = (file, args, options) => {
  assert.equal(file, '/opt/search/python/bin/python3');
  assert.deepEqual(args, ['-B', '/opt/mybot/search.py']);
  assert.equal(options.env.PYTHONPATH, '/opt/search/site-packages');
  assert.equal(options.env.PHONE_OWNER, undefined);
  return spawn(process.execPath, ['--eval', ${JSON.stringify(worker)}], { ...options, cwd: undefined });
};
syncBuiltinESMExports();
`;

async function run(args, socketPath = '') {
  const child = spawn(process.execPath, ['--import', `data:text/javascript;base64,${Buffer.from(preload).toString('base64')}`, cli, ...args], {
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

test('search CLI fetches current settings and passes the query and credentials to its worker', async t => {
  const socketPath = process.platform === 'win32' ? `\\\\.\\pipe\\mybot-search-${randomUUID()}` : path.join(os.tmpdir(), `search-${randomUUID()}.sock`);
  const received = [];
  let settings = { engine: 'paid', apiKey: 'private-key' };
  const server = net.createServer(socket => {
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      if (!input.includes('\n')) return;
      const payload = JSON.parse(input.split('\n')[0]);
      received.push(payload);
      socket.end(JSON.stringify(settings
        ? { id: payload.id, ok: true, result: settings }
        : { id: payload.id, ok: false, error: { code: 'search_not_configured', message: 'Select a default search engine.' } }) + '\n');
    });
  });
  server.listen(socketPath);
  await once(server, 'listening');
  t.after(() => new Promise(resolve => server.close(resolve)));
  const query = '"quoted" \u65e5\u672c\u8a9e \u{1f600} $(echo injected)';
  const response = await run([query], socketPath);
  assert.equal(response.code, 0, response.stdout);
  assert.equal(response.stderr, '');
  assert.deepEqual(JSON.parse(response.stdout), {
    ok: true, result: [{ title: 'paid', url: 'https://example.com', summary: query }],
  });
  for (const query of ['fail', 'oversized']) {
    const failed = await run([query], socketPath);
    assert.equal(failed.code, 1);
    assert.equal(JSON.parse(failed.stdout).error.code, 'search_failed');
    assert.equal(failed.stdout.includes('private-key'), false);
    assert.equal(failed.stderr, '');
  }
  settings = { engine: 'free' };
  const afterChange = await run([query], socketPath);
  assert.equal(afterChange.code, 0, afterChange.stdout);
  assert.equal(JSON.parse(afterChange.stdout).result[0].title, 'free');
  settings = null;
  const notConfigured = await run([query], socketPath);
  assert.equal(notConfigured.code, 1);
  assert.equal(JSON.parse(notConfigured.stdout).error.code, 'search_not_configured');
  assert.equal(received.length, 5);
  for (const { id, ...request } of received) {
    assert.deepEqual(request, { command: 'search-config', owner: 'search-conversation', args: {}, timeoutMs: 10_000 });
  }
});

test('search CLI validates arguments before attempting a connection', async () => {
  for (const args of [[], ['one', 'two']]) {
    assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' });
  }
  for (const query of ['', '   ', '\u001f', '\u{1f600}'.repeat(129)]) {
    assert.throws(() => parseArgs([query]), { code: 'invalid_arguments' });
  }
  const maximum = '\u{1f600}'.repeat(128);
  assert.deepEqual(parseArgs([maximum]), { query: maximum });
  const invalid = await run([]);
  assert.equal(invalid.code, 2);
  assert.equal(JSON.parse(invalid.stdout).error.code, 'INVALID_ARGUMENT');
  const invalidQuery = await run([' ']);
  assert.equal(invalidQuery.code, 1);
  assert.equal(JSON.parse(invalidQuery.stdout).error.code, 'invalid_arguments');
  const missingApp = await run(['query']);
  assert.equal(missingApp.code, 1);
  assert.equal(JSON.parse(missingApp.stdout).error.code, 'UNAVAILABLE');
  const help = await run(['--help']);
  assert.equal(help.code, 0);
  assert.match(help.stdout, /search\.mjs/);
});
