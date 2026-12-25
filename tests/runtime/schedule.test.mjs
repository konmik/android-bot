import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { parseArgs } from '../../agent/.agents/skills/schedule/scripts/schedule.mjs';

const cliPath = fileURLToPath(new URL('../../agent/.agents/skills/schedule/scripts/schedule.mjs', import.meta.url));

async function bridge(t, handler) {
  const socketPath = process.platform === 'win32'
    ? `\\\\.\\pipe\\com.zoffl.android.bot-schedule-${randomUUID()}`
    : path.join(os.tmpdir(), `schedule-${randomUUID()}.sock`);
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

async function run(args, socketPath) {
  const child = spawn(process.execPath, [cliPath, ...args], {
    env: { ...process.env, PHONE_SOCKET: socketPath ?? '', PHONE_OWNER: 'test-conversation' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  const [code] = await once(child, 'close');
  return { code, stdout, stderr };
}

test('CLI lists persisted task results using the authenticated schedule route', async t => {
  let received;
  const tasks = [{ id: 'task-1', status: 'completed', lastRun: { output: 'done' } }];
  const socketPath = await bridge(t, (payload, socket) => {
    received = payload;
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { tasks } }) + '\n');
  });
  const output = await run(['list'], socketPath);
  assert.equal(output.code, 0);
  assert.equal(output.stderr, '');
  assert.match(received.id, /^[0-9a-f-]{36}$/);
  assert.equal(received.owner, 'test-conversation');
  assert.equal(received.command, 'schedule');
  assert.deepEqual(received.args, { operation: 'list' });
  assert.equal(received.timeoutMs, 10000);
  assert.deepEqual(JSON.parse(output.stdout), { ok: true, result: { tasks } });
});

test('CLI sends Pi, shell, and intent schedules without changing action contents', async t => {
  const received = [];
  const socketPath = await bridge(t, (payload, socket) => {
    received.push(payload.args);
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { task: { id: `task-${received.length}` } } }) + '\n');
  });
  const cases = [
    ['--at', '2027-01-01T10:00:00+01:00', '--pi', 'Check project status', '--name', 'Summary', '--timeout-seconds', '120'],
    ['--cron', '*/15 8-18 * * 1-5', '--shell', 'printf "%s" "$HOME"'],
    ['--at', '2027-01-01T10:00:00Z', '--intent', '{"mode":"broadcast","action":"app.REFRESH","package":"example.app","extras":{"count":3,"enabled":true},"categories":["app.CATEGORY"]}'],
  ];
  for (const args of cases) {
    const output = await run(['add', ...args, '--cwd', '/workspace', '--timezone', 'Europe/Berlin'], socketPath);
    assert.equal(output.code, 0, output.stdout);
    assert.equal(JSON.parse(output.stdout).ok, true);
  }
  assert.deepEqual(received[0], {
    operation: 'add', at: '2027-01-01T10:00:00+01:00', timezone: 'Europe/Berlin', cwd: '/workspace',
    name: 'Summary', timeoutSeconds: 120, action: { type: 'pi', prompt: 'Check project status' },
  });
  assert.equal(received[1].cron, '*/15 8-18 * * 1-5');
  assert.deepEqual(received[1].action, { type: 'shell', command: 'printf "%s" "$HOME"' });
  assert.deepEqual(received[2].action, { type: 'intent', intent: {
    mode: 'broadcast', action: 'app.REFRESH', package: 'example.app', extras: { count: 3, enabled: true }, categories: ['app.CATEGORY'],
  } });
});

test('CLI sends status, cancellation, and deletion operations', async t => {
  const received = [];
  const socketPath = await bridge(t, (payload, socket) => {
    received.push(payload.args);
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: payload.args }) + '\n');
  });
  const id = 'ABEiM0RVZneImaq7zN3u_w';
  for (const args of [['status'], ['cancel', id], ['delete', id]]) {
    assert.equal((await run(args, socketPath)).code, 0);
  }
  assert.deepEqual(received, [{ operation: 'status' }, { operation: 'cancel', id }, { operation: 'delete', id }]);
});

test('CLI sends canonical task references beginning with a hyphen unchanged', async t => {
  const received = [];
  const socketPath = await bridge(t, (payload, socket) => {
    received.push(payload.args);
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: payload.args }) + '\n');
  });
  const id = '-AAAAAAAAAAAAAAAAAAAAA';
  for (const operation of ['cancel', 'delete']) {
    const output = await run([operation, id], socketPath);
    assert.equal(output.code, 0, output.stdout);
    assert.deepEqual(JSON.parse(output.stdout).result, { operation, id });
  }
  assert.deepEqual(received, [{ operation: 'cancel', id }, { operation: 'delete', id }]);
});

test('CLI preserves exact alarm permission errors and exits unsuccessfully', async t => {
  const error = { code: 'EXACT_ALARM_PERMISSION_REQUIRED', message: 'Grant access', details: { intent: { action: 'android.settings.REQUEST_SCHEDULE_EXACT_ALARM', data: 'package:example.app' } } };
  const socketPath = await bridge(t, (payload, socket) => socket.end(JSON.stringify({ id: payload.id, ok: false, error }) + '\n'));
  const output = await run(['add', '--cron', '0 9 * * *', '--pi', 'Summarize'], socketPath);
  assert.equal(output.code, 1);
  assert.deepEqual(JSON.parse(output.stdout).error, error);
  const unavailable = await run(['status']);
  assert.equal(unavailable.code, 1);
  assert.equal(JSON.parse(unavailable.stdout).error.code, 'UNAVAILABLE');
});

test('CLI rejects invalid arguments before attempting a bridge connection', async () => {
  for (const args of [
    ['unknown'], ['list', 'extra'], ['status', '--name', 'x'], ['cancel'], ['delete', '--all'],
    ...['', 'task-1', '00112233-4455-6677-8899-aabbccddeeff', 'AAAAAAAAAAAAAAAAAAAAAB', 'AAAAAAAAAAAAAAAAAAAAAA=', 'AAAAAAAAAAAAAAAAAAAAA/', 'AAAAAAAAAAAAAAAAAAAAAA\n'].flatMap(id => [['cancel', id], ['delete', id]]),
    ['add', '--at', '2027-01-01T10:00:00', '--pi', 'x'],
    ['add', '--cron', '* * * *', '--shell', 'x'],
    ['add', '--cron', '* * * * *', '--pi', 'x', '--shell', 'y'],
    ['add', '--cron', '* * * * *', '--pi', 'x', '--pi', 'y'],
    ['add', '--cron', '* * * * *', '--pi', 'x', '--unknown', 'y'],
    ['add', '--cron', '* * * * *', '--pi', 'x', '--timeout-seconds', '3601'],
    ['add', '--cron', '* * * * *', '--intent', '{"action":"x","extras":{"nested":{}}}'],
  ]) {
    const output = await run(args);
    assert.equal(output.code, 2, args.join(' '));
    assert.equal(JSON.parse(output.stdout).error.code, 'INVALID_ARGUMENT');
  }
  const help = await run(['--help']);
  assert.equal(help.code, 0);
  assert.match(help.stdout, /schedule\.mjs COMMAND/);
});

test('argument validation rejects invalid dates, timezones, options, and intent shapes', () => {
  const add = (...args) => ['add', '--pi', 'Check', ...args];
  for (const args of [
    add(), add('--at', '2027-01-01T10:00:00Z', '--cron', '* * * * *'),
    ...['2027-02-29T10:00:00Z', '2028-02-30T10:00:00Z', '2027-00-01T10:00:00Z', '2027-13-01T10:00:00Z', '2027-01-00T10:00:00Z', '2027-01-01T24:00:00Z', '2027-01-01T10:60:00Z', '2027-01-01T10:00:60Z', '2027-01-01T10:00:00+18:01', '2027-01-01T10:00:00+01:60'].map(at => add('--at', at)),
    add('--cron', '0 9 * JAN MON'), add('--cron', '* * * * *', '--timezone', 'No/Such_Zone'),
    ...['0', '-1', '1.5', 'Infinity', '9007199254740993'].map(timeout => add('--cron', '* * * * *', '--timeout-seconds', timeout)),
    add('--cron', '* * * * *', '--cwd', ''), add('--cron', '* * * * *', '--name'),
    ...['null', '[]', '{', '{"data":"https://example.com"}', '{"action":"x","mode":"other"}', '{"action":"x","unknown":1}', '{"action":"x","extras":[]}', '{"action":"x","extras":{"x":null}}', '{"action":"x","categories":[1]}', '{"action":"x","package":1}', '{"uri":"intent:test","action":"x"}'].map(intent => ['add', '--cron', '* * * * *', '--intent', intent]),
  ]) assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' }, args.join(' '));
});

test('schedule captures session defaults and accepts leap dates and intent modes', () => {
  const parsed = parseArgs(['add', '--at', '2028-02-29T10:00:00.123456789Z', '--pi', 'Check']);
  assert.equal(parsed.args.cwd, process.cwd());
  assert.equal(Object.hasOwn(parsed.args, 'timezone'), false);
  for (const mode of ['activity', 'broadcast', 'service']) {
    assert.deepEqual(parseArgs(['add', '--cron', '0 9 * * *', '--intent', JSON.stringify({ mode, uri: 'intent:test' })]).args.action,
      { type: 'intent', intent: { mode, uri: 'intent:test' } });
  }
});
