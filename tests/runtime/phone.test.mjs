import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test, { beforeEach } from 'node:test';
import { parseArgs, request } from '../../agent/.agents/skills/device-control/scripts/control.mjs';

beforeEach(t => { t.mock.timers.enable({ apis: ['setTimeout'] }); });

const cliPath = fileURLToPath(new URL('../../agent/.agents/skills/device-control/scripts/control.mjs', import.meta.url));

async function bridge(t, handler) {
  const socketPath = process.platform === 'win32'
    ? `\\\\.\\pipe\\mybot-phone-${randomUUID()}`
    : path.join(os.tmpdir(), `phone-${randomUUID()}.sock`);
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

function run(args, socketPath) {
  const child = spawn(process.execPath, [cliPath, ...args], {
    env: { ...process.env, PHONE_SOCKET: socketPath ?? '', PHONE_OWNER: 'test-conversation' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  return once(child, 'close').then(([code]) => ({ code, stdout, stderr }));
}

test('CLI sends a screenshot coordinate action and returns the bridge response', async t => {
  let received;
  const socketPath = await bridge(t, (payload, socket) => {
    received = payload;
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { clicked: true } }) + '\n');
  });
  const output = await run(['tap', '20', '40', '--screenshot-id', 'frame-1'], socketPath);
  assert.equal(output.code, 0);
  assert.equal(output.stderr, '');
  assert.match(received.id, /^[0-9a-f-]{36}$/);
  assert.equal(received.owner, 'test-conversation');
  assert.equal(received.command, 'tap');
  assert.deepEqual(received.args, { screenshotId: 'frame-1', x: 20, y: 40 });
  assert.equal(received.timeoutMs, 10000);
  assert.deepEqual(JSON.parse(output.stdout), { ok: true, result: { clicked: true } });
});

test('CLI sends coordinate gestures without a screenshot ID for session lookup', async t => {
  const received = [];
  const socketPath = await bridge(t, (payload, socket) => {
    received.push(payload);
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { performed: true } }) + '\n');
  });
  for (const args of [['tap', '20', '40'], ['long-press', '20', '40'], ['swipe', '10', '20', '30', '40']]) {
    const output = await run(args, socketPath);
    assert.equal(output.code, 0);
    assert.equal(output.stderr, '');
    assert.equal(JSON.parse(output.stdout).result.performed, true);
  }
  assert.deepEqual(received.map(({ owner, command, args }) => ({ owner, command, args })), [
    { owner: 'test-conversation', command: 'tap', args: { x: 20, y: 40 } },
    { owner: 'test-conversation', command: 'long-press', args: { x: 20, y: 40 } },
    { owner: 'test-conversation', command: 'swipe', args: { x1: 10, y1: 20, x2: 30, y2: 40 } },
  ]);
});

test('CLI returns bridge errors without success exit', async t => {
  const socketPath = await bridge(t, (payload, socket) => {
    socket.end(JSON.stringify({ id: payload.id, ok: false, error: { code: 'AMBIGUOUS', message: 'Multiple matches', details: { matches: ['e1', 'e2'] } } }) + '\n');
  });
  const output = await run(['tap', '20', '40', '--screenshot-id', 'frame-1'], socketPath);
  assert.equal(output.code, 1);
  assert.equal(JSON.parse(output.stdout).error.code, 'AMBIGUOUS');
  assert.deepEqual(JSON.parse(output.stdout).error.details.matches, ['e1', 'e2']);
  const disabled = await run(['status']);
  assert.equal(disabled.code, 1);
  assert.equal(JSON.parse(disabled.stdout).error.code, 'UNAVAILABLE');
});

test('CLI keeps screenshot files usable without printing the private coordinate frame', async t => {
  const screenshotId = randomUUID();
  const result = { screenshotId, path: '/device-control/screenshots/capture-12345.png', width: 1, height: 1, screenWidth: 2, screenHeight: 2 };
  const socketPath = await bridge(t, (payload, socket) => {
    socket.end(JSON.stringify({ id: payload.id, ok: true, result }) + '\n');
  });
  const output = await run(['screenshot'], socketPath);
  assert.equal(output.code, 0);
  assert.deepEqual(JSON.parse(output.stdout), { ok: true, result: { path: result.path, width: 1, height: 1, screenWidth: 2, screenHeight: 2 } });
  assert.ok(!output.stdout.includes(screenshotId));
  const raw = await request(parseArgs(['screenshot']), { socketPath, owner: 'test' });
  assert.equal(raw.result.screenshotId, screenshotId);
  assert.equal(Object.hasOwn(raw, 'id'), false);
});

test('CLI rejects invalid commands before connecting', async () => {
  for (const args of [['click'], ['tap', '-1', '4'], ['press', 'power'], ['status', '--text', 'anything'], ['wait', 'idle', '--quiet-ms', '1000', '--timeout-ms', '500']]) {
    const output = await run(args);
    assert.equal(output.code, 2, args.join(' '));
    assert.equal(JSON.parse(output.stdout).error.code, 'INVALID_ARGUMENT');
  }
  const output = await run(['--help']);
  assert.equal(output.code, 0);
  assert.match(output.stdout, /control\.mjs COMMAND/);
});

test('focused input, idle wait, gestures and intents produce the documented arguments', () => {
  assert.deepEqual(parseArgs(['press', 'back']).args, { action: 'back' });
  assert.deepEqual(parseArgs(['editor-action']).args, {});
  assert.deepEqual(parseArgs(['wait', 'idle']), { command: 'wait', args: { idle: true, quietMs: 500 }, timeoutMs: 30000 });
  assert.deepEqual(parseArgs(['type', '']).args, { value: '' });
  assert.deepEqual(parseArgs(['type', '--value', '']).args, { value: '' });
  assert.deepEqual(parseArgs(['intent', '--action', 'android.intent.action.VIEW', '--data', 'https://example.com']).args, {
    action: 'android.intent.action.VIEW', data: 'https://example.com',
  });
  assert.deepEqual(parseArgs(['swipe', '10', '20', '30', '40', '--screenshot-id', 'frame', '--duration-ms', '800']).args,
    { screenshotId: 'frame', durationMs: 800, x1: 10, y1: 20, x2: 30, y2: 40 });
  for (const command of ['screen', 'find', 'click', 'long-click', 'scroll']) {
    assert.throws(() => parseArgs([command]), { code: 'INVALID_ARGUMENT' });
  }
  assert.throws(() => parseArgs(['type', 'text', '--text', 'Entry']), /Unknown option/);
});

test('hidden launch pins the launch request without changing intent fields', async t => {
  const socketPath = await bridge(t, (payload, socket) => {
    assert.equal(payload.command, 'intent');
    assert.deepEqual(payload.args, { hidden: true, package: 'com.android.settings' });
    assert.equal(payload.timeoutMs, 45000);
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { hidden: true, displayId: 4, taskId: 12 } }) + '\n');
  });
  const output = await run(['intent', '--hidden', '--package', 'com.android.settings'], socketPath);
  assert.equal(output.code, 0);
  assert.equal(JSON.parse(output.stdout).result.hidden, true);
  assert.equal(parseArgs(['intent', '--hidden', '--package', 'com.android.settings', '--timeout-ms', '5000']).timeoutMs, 5000);
  assert.deepEqual(parseArgs(['intent', 'intent:#Intent;action=android.settings.SETTINGS;end', '--hidden']).args, {
    uri: 'intent:#Intent;action=android.settings.SETTINGS;end', hidden: true,
  });
  assert.throws(() => parseArgs(['screenshot', '--hidden']), /Unknown option/);
  assert.throws(() => parseArgs(['intent', '--hidden']), /intent requires/);
  assert.throws(() => parseArgs(['intent', 'intent:#Intent;end', '--hidden', '--package', 'com.android.settings']), /intent URI or intent options/);
});

test('invalid options and unsafe argument shapes are rejected', () => {
  for (const args of [
    ['click', '--text', 'More', '--text', 'Other'],
    ['click', '--ref', 'e1', '--text', 'More'],
    ['click', '--text'],
    ['type', 'hello', '--value', 'world', '--ref', 'e1'],
    ['swipe', '0', '1', '2'],
    ['scroll', '--until', '{"unknown":"x"}'],
    ['scroll', '--max-scrolls', '0'],
    ['scroll', '--max-scrolls', '201'],
    ['swipe', '0', '1', '2', '3', '--duration-ms', '5001'],
    ['wait', 'idle', '--quiet-ms', '49'],
    ['wait', 'idle', '--quiet-ms', '10001'],
    ['scroll', '--direction', 'back'],
    ['wait', '--text', 'x', '--quiet-ms', '500'],
    ['wait', 'idle', '--text', 'x'],
    ['status', '--timeout-ms', '120001'],
    ['status', '--timeout-ms', '1.5'],
    ['intent', '--action', 'x', '--extras', '{"nested":{}}'],
    ['intent', '--action', 'x', '--categories', '[1]'],
    ['intent', '--data', 'https://example.com'],
    ['editor-action', '--ref', 'e2', '--action', 'unknown'],
  ]) assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' }, args.join(' '));
});

test('bridge responses may arrive across multiple packets', async t => {
  const socketPath = await bridge(t, (payload, socket) => {
    const output = JSON.stringify({ id: payload.id, ok: true, result: { text: 'hello' } }) + '\n';
    socket.write(output.slice(0, 12));
    setImmediate(() => socket.end(output.slice(12)));
  });
  const response = await request(parseArgs(['screenshot']), { socketPath, owner: 'test' });
  assert.deepEqual(response, { ok: true, result: { text: 'hello' } });
});

test('bridge rejects malformed, mismatched and oversized responses', async t => {
  for (const output of ['{\n', '{"id":"wrong","ok":true}\n', 'x'.repeat(4 * 1024 * 1024 + 1)]) {
    const socketPath = await bridge(t, (_, socket) => socket.end(output));
    await assert.rejects(request(parseArgs(['status']), { socketPath, owner: 'test' }), error => ['INVALID_RESPONSE', 'RESPONSE_TOO_LARGE'].includes(error.code));
  }
});

test('closed bridge and oversized requests return structured failures', async t => {
  const socketPath = await bridge(t, (_, socket) => socket.end());
  await assert.rejects(request(parseArgs(['status']), { socketPath, owner: 'test' }), { code: 'INVALID_RESPONSE' });
  await assert.rejects(request({ command: 'type', args: { value: 'x'.repeat(4 * 1024 * 1024) }, timeoutMs: 10000 }, { socketPath, owner: 'test' }), { code: 'REQUEST_TOO_LARGE' });
  const controller = new AbortController();
  controller.abort();
  await assert.rejects(request(parseArgs(['status']), { socketPath, owner: 'test', signal: controller.signal }), { code: 'CANCELLED' });
});

test('abort closes the bridge connection', async t => {
  let connected;
  const ready = new Promise(resolve => { connected = resolve; });
  let disconnected;
  const closed = new Promise(resolve => { disconnected = resolve; });
  const socketPath = await bridge(t, (_, socket) => {
    socket.on('end', disconnected);
    connected();
  });
  const controller = new AbortController();
  const pending = request(parseArgs(['wait', 'idle']), { socketPath, owner: 'test', signal: controller.signal });
  await ready;
  controller.abort();
  await assert.rejects(pending, { code: 'CANCELLED' });
  await closed;
});

test('deadline closes the bridge connection at the default timeout', async t => {
  let connected;
  const ready = new Promise(resolve => { connected = resolve; });
  let disconnected;
  const closed = new Promise(resolve => { disconnected = resolve; });
  const socketPath = await bridge(t, (_, socket) => {
    socket.on('end', disconnected);
    connected();
  });
  let settled = false;
  const pending = request(parseArgs(['wait', 'idle']), { socketPath, owner: 'test' })
    .finally(() => { settled = true; });
  const failure = assert.rejects(pending, { code: 'TIMEOUT' });
  await ready;
  t.mock.timers.tick(30_999);
  await Promise.resolve();
  assert.equal(settled, false);
  t.mock.timers.tick(1);
  await failure;
  await closed;
});

test('CLI installed-app lookup sends the optional query and returns all matching records', async t => {
  const received = [];
  const apps = [{ name: 'Waterfox', package: 'net.waterfox.android.release', launchers: [
    { name: 'Waterfox', component: 'net.waterfox.android.release/.App' },
  ] }];
  const socketPath = await bridge(t, (payload, socket) => {
    received.push(payload);
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: { apps } }) + '\n');
  });
  const output = await run(['apps', '--query', 'Waterfox'], socketPath);
  assert.equal(output.code, 0);
  assert.equal(output.stderr, '');
  assert.deepEqual(JSON.parse(output.stdout), { ok: true, result: { apps } });
  assert.equal(received[0].command, 'apps');
  assert.equal(received[0].owner, 'test-conversation');
  assert.deepEqual(received[0].args, { query: 'Waterfox' });
  assert.deepEqual(parseArgs(['apps']), { command: 'apps', args: {}, timeoutMs: 10000 });
  assert.deepEqual(parseArgs(['apps', '--query', '']), { command: 'apps', args: { query: '' }, timeoutMs: 10000 });
});

test('CLI installed-app lookup rejects malformed arguments', () => {
  for (const args of [
    ['apps', 'Waterfox'], ['apps', '--query'], ['apps', '--query', 'One', '--query', 'Two'],
    ['apps', '--hidden'], ['apps', '--package', 'net.waterfox.android.release'],
  ]) assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' });
});
