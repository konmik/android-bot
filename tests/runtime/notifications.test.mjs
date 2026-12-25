import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { parseArgs } from '../../agent/.agents/skills/notify-user/scripts/notify.mjs';

const cliPath = fileURLToPath(new URL('../../agent/.agents/skills/notify-user/scripts/notify.mjs', import.meta.url));

async function run(args, socketPath = '') {
  const child = spawn(process.execPath, [cliPath, ...args], {
    env: { ...process.env, PHONE_SOCKET: socketPath, PHONE_OWNER: 'test-conversation' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  const [code] = await once(child, 'close');
  return { code, stdout, stderr };
}

async function bridge(t, handler) {
  const socketPath = process.platform === 'win32'
    ? `\\\\.\\pipe\\com.zoffl.android.bot-notifications-${randomUUID()}`
    : path.join(os.tmpdir(), `notifications-${randomUUID()}.sock`);
  const sockets = new Set();
  const server = net.createServer(socket => {
    sockets.add(socket);
    socket.on('close', () => sockets.delete(socket));
    socket.on('error', () => {});
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      if (input.includes('\n')) handler(JSON.parse(input.split('\n')[0]), socket);
    });
  });
  server.listen(socketPath);
  await once(server, 'listening');
  t.after(async () => {
    for (const socket of sockets) socket.destroy();
    await new Promise(resolve => server.close(resolve));
  });
  return socketPath;
}

test('notification CLI sends the title and multiline body unchanged', async t => {
  const title = ' Task finished ';
  const body = 'First line\nSecond line with "quotes" and $symbols.';
  const socketPath = await bridge(t, (payload, socket) => {
    assert.equal(payload.command, 'notification');
    assert.equal(payload.owner, 'test-conversation');
    assert.deepEqual(payload.args, { title, body });
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { posted: true } }) + '\n');
  });
  const output = await run(['--title', title, '--body', body], socketPath);
  assert.equal(output.code, 0, output.stdout);
  assert.equal(output.stderr, '');
  assert.deepEqual(JSON.parse(output.stdout), { ok: true, result: { posted: true } });
});

test('notification CLI propagates blocked notification errors', async t => {
  const error = { code: 'permission_required', message: 'Allow notifications in Android Settings.' };
  const socketPath = await bridge(t, (payload, socket) => {
    socket.end(JSON.stringify({ id: payload.id, ok: false, error }) + '\n');
  });
  const output = await run(['--title', 'Title', '--body', 'Body'], socketPath);
  assert.equal(output.code, 1);
  assert.deepEqual(JSON.parse(output.stdout).error, error);
});

test('notification CLI sends the optional bot folder', async t => {
  let bot = 'daily-news';
  const socketPath = await bridge(t, (payload, socket) => {
    assert.deepEqual(payload.args, { title: 'Question', body: 'Which report?', bot });
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { posted: true } }) + '\n');
  });
  const output = await run(['--title', 'Question', '--body', 'Which report?', '--bot', 'daily-news'], socketPath);
  assert.equal(output.code, 0, output.stdout);
  bot = '--bot';
  const prefixed = await run(['--title', 'Question', '--body', 'Which report?', '--bot', bot], socketPath);
  assert.equal(prefixed.code, 0, prefixed.stdout);
});

test('notification CLI rejects invalid arguments before connecting', async () => {
  for (const args of [
    ['--title', 'Title'], ['--body', 'Body'], ['--title'],
    ['--title', '', '--body', 'Body'], ['--title', 'Title', '--body', ' \n'],
    ['--title', 'Title', '--body', 'Body', '--title', 'Other'],
    ['--title', 'Title', '--body', 'Body', '--unknown', 'x'],
    ['--title', 'Title', '--body', 'Body', '--bot'],
    ['--title', 'Title', '--body', 'Body', '--bot', ' '],
    ['--title', 'Title', '--body', 'Body', '--bot', 'One', '--bot', 'Two'],
  ]) assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' }, JSON.stringify(args));
  const invalid = await run(['--title', 'Title']);
  assert.equal(invalid.code, 2);
  assert.equal(JSON.parse(invalid.stdout).error.code, 'INVALID_ARGUMENT');
  const unavailable = await run(['--title', 'Title', '--body', 'Body']);
  assert.equal(unavailable.code, 1);
  assert.equal(JSON.parse(unavailable.stdout).error.code, 'UNAVAILABLE');
  const help = await run(['--help']);
  assert.equal(help.code, 0);
  assert.match(help.stdout, /--title TITLE --body BODY/);
});
