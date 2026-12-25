import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test, { beforeEach } from 'node:test';
import { help, parseArgs, request, stripPrivateFields } from '../../agent/.agents/skills/device-control/scripts/control.mjs';

beforeEach(t => { t.mock.timers.enable({ apis: ['setTimeout'] }); });

const cliPath = fileURLToPath(new URL('../../agent/.agents/skills/device-control/scripts/control.mjs', import.meta.url));

async function bridge(t, handler) {
  const socketPath = process.platform === 'win32'
    ? `\\\\.\\pipe\\com.zoffl.android.bot-phone-${randomUUID()}`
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

function run(args, socketPath, extraEnv = {}) {
  const child = spawn(process.execPath, [cliPath, ...args], {
    env: { ...process.env, PHONE_SOCKET: socketPath ?? '', PHONE_OWNER: 'test-conversation', ...extraEnv },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  return once(child, 'close').then(([code]) => ({ code, stdout, stderr }));
}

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
  assert.match(received[0].id, /^[0-9a-f-]{36}$/);
  assert.deepEqual(received.map(({ owner, command, args, timeoutMs }) => ({ owner, command, args, timeoutMs })), [
    { owner: 'test-conversation', command: 'tap', args: { x: 20, y: 40 }, timeoutMs: 10000 },
    { owner: 'test-conversation', command: 'long-press', args: { x: 20, y: 40 }, timeoutMs: 10000 },
    { owner: 'test-conversation', command: 'swipe', args: { x1: 10, y1: 20, x2: 30, y2: 40 }, timeoutMs: 10000 },
  ]);
});

test('CLI rejects --screenshot-id as an unknown option', async () => {
  for (const args of [
    ['tap', '20', '40', '--screenshot-id', 'frame-1'],
    ['long-press', '20', '40', '--screenshot-id', 'frame-1'],
    ['swipe', '10', '20', '30', '40', '--screenshot-id', 'frame-1'],
  ]) {
    assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT', message: /Unknown option --screenshot-id/ });
    const output = await run(args);
    assert.equal(output.code, 2);
    assert.equal(JSON.parse(output.stdout).error.code, 'INVALID_ARGUMENT');
  }
});

test('CLI returns bridge errors without success exit', async t => {
  const socketPath = await bridge(t, (payload, socket) => {
    socket.end(JSON.stringify({ id: payload.id, ok: false, error: { code: 'AMBIGUOUS', message: 'Multiple matches', details: { matches: ['e1', 'e2'] } } }) + '\n');
  });
  const output = await run(['tap', '20', '40'], socketPath);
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

test('CLI rejects invalid commands before connecting and help documents batch without phone tool or screenshot-id', async () => {
  for (const args of [['click'], ['tap', '-1', '4'], ['press', 'power'], ['status', '--text', 'anything'], ['wait', 'idle', '--quiet-ms', '1000', '--timeout-ms', '500']]) {
    const output = await run(args);
    assert.equal(output.code, 2, args.join(' '));
    assert.equal(JSON.parse(output.stdout).error.code, 'INVALID_ARGUMENT');
  }
  const output = await run(['--help']);
  assert.equal(output.code, 0);
  assert.match(output.stdout, /control\.mjs COMMAND/);
  assert.match(output.stdout, /batch JSON_ACTIONS/);
  assert.match(output.stdout, /--main-screen/);
  assert.ok(!help.includes('--hidden'));
  assert.ok(!help.includes('--screenshot-id'));
  assert.ok(!help.includes('(phone)'));
});

test('focused input, idle wait, gestures and intents produce the documented arguments', () => {
  assert.deepEqual(parseArgs(['press', 'back']).args, { action: 'back' });
  assert.deepEqual(parseArgs(['editor-action']).args, {});
  assert.deepEqual(parseArgs(['wait', 'idle']), { command: 'wait', args: { idle: true, quietMs: 500 }, timeoutMs: 30000 });
  assert.deepEqual(parseArgs(['type', '']).args, { value: '' });
  assert.deepEqual(parseArgs(['type', '--value', '']).args, { value: '' });
  assert.deepEqual(parseArgs(['intent', '--action', 'android.intent.action.VIEW', '--data', 'https://example.com']), {
    command: 'intent',
    args: { action: 'android.intent.action.VIEW', data: 'https://example.com' },
    timeoutMs: 45000,
  });
  assert.deepEqual(parseArgs(['swipe', '10', '20', '30', '40', '--duration-ms', '800']).args,
    { durationMs: 800, x1: 10, y1: 20, x2: 30, y2: 40 });
  for (const command of ['screen', 'find', 'click', 'long-click', 'scroll']) {
    assert.throws(() => parseArgs([command]), { code: 'INVALID_ARGUMENT' });
  }
  assert.throws(() => parseArgs(['type', 'text', '--text', 'Entry']), /Unknown option/);
});

test('intent defaults to virtual screen and --main-screen opts into main screen without changing intent fields', async t => {
  const received = [];
  const socketPath = await bridge(t, (payload, socket) => {
    received.push(payload);
    const hidden = payload.args.hidden !== false;
    socket.end(JSON.stringify({ id: payload.id, ok: true, result: hidden ? { hidden: true, displayId: 4, taskId: 12 } : { hidden: false } }) + '\n');
  });
  const virtualOutput = await run(['intent', '--package', 'com.android.settings'], socketPath);
  assert.equal(virtualOutput.code, 0);
  assert.equal(JSON.parse(virtualOutput.stdout).result.hidden, true);
  assert.equal(received[0].command, 'intent');
  assert.deepEqual(received[0].args, { package: 'com.android.settings' });
  assert.equal(received[0].timeoutMs, 45000);

  const mainOutput = await run(['intent', '--main-screen', '--package', 'com.android.settings'], socketPath);
  assert.equal(mainOutput.code, 0);
  assert.equal(JSON.parse(mainOutput.stdout).result.hidden, false);
  assert.equal(received[1].command, 'intent');
  assert.deepEqual(received[1].args, { hidden: false, package: 'com.android.settings' });
  assert.equal(received[1].timeoutMs, 10000);

  assert.equal(parseArgs(['intent', '--package', 'com.android.settings', '--timeout-ms', '5000']).timeoutMs, 5000);
  assert.equal(parseArgs(['intent', '--main-screen', '--package', 'com.android.settings', '--timeout-ms', '5000']).timeoutMs, 5000);
  assert.deepEqual(parseArgs(['intent', 'intent:#Intent;action=android.settings.SETTINGS;end']), {
    command: 'intent',
    args: { uri: 'intent:#Intent;action=android.settings.SETTINGS;end' },
    timeoutMs: 45000,
  });
  assert.deepEqual(parseArgs(['intent', 'intent:#Intent;action=android.settings.SETTINGS;end', '--main-screen']), {
    command: 'intent',
    args: { uri: 'intent:#Intent;action=android.settings.SETTINGS;end', hidden: false },
    timeoutMs: 10000,
  });
  assert.throws(() => parseArgs(['intent', '--hidden', '--package', 'com.android.settings']), /Unknown option/);
  assert.throws(() => parseArgs(['screenshot', '--main-screen']), /Unknown option/);
  assert.throws(() => parseArgs(['intent', '--main-screen']), /intent requires/);
  assert.throws(() => parseArgs(['intent', 'intent:#Intent;end', '--main-screen', '--package', 'com.android.settings']), /intent URI or intent options/);
});

test('batch builds multi-step requests with default idle wait and final screenshot', async t => {
  let received;
  const socketPath = await bridge(t, (payload, socket) => {
    received = payload;
    socket.end(JSON.stringify({
      id: payload.id,
      ok: true,
      result: {
        results: [
          { command: 'tap', result: { performed: true } },
          { command: 'type', result: { entered: true } },
          { command: 'editor-action', result: { performed: true } },
          { command: 'wait', result: { idle: true } },
          {
            command: 'screenshot',
            id: 'req-1',
            owner: 'owner-1',
            result: {
              screenshotId: 'secret-frame',
              sessionId: 'secret-session',
              path: '/device-control/screenshots/batch-1.png',
              width: 720,
              height: 1280,
              displayId: 0,
              rotation: 0,
              screenWidth: 1080,
              screenHeight: 1920,
              scaleX: 1.5,
              scaleY: 1.5,
            },
          },
        ],
      },
    }) + '\n');
  });
  const actions = [
    { command: 'tap', x: 100, y: 200 },
    { command: 'type', value: 'hello' },
    { command: 'editor-action' },
  ];
  const output = await run(['batch', JSON.stringify(actions)], socketPath);
  assert.equal(output.code, 0);
  assert.equal(output.stderr, '');
  assert.equal(received.command, 'batch');
  assert.equal(received.timeoutMs, 50000);
  assert.deepEqual(received.args.actions, [
    { command: 'tap', args: { x: 100, y: 200 }, timeoutMs: 10000 },
    { command: 'type', args: { value: 'hello' }, timeoutMs: 10000 },
    { command: 'editor-action', args: {}, timeoutMs: 10000 },
    { command: 'wait', args: { idle: true, quietMs: 300 }, timeoutMs: 10000 },
    { command: 'screenshot', args: {}, timeoutMs: 10000 },
  ]);
  const parsed = JSON.parse(output.stdout);
  assert.equal(parsed.ok, true);
  assert.deepEqual(parsed.result.results.at(-1), {
    command: 'screenshot',
    result: {
      path: '/device-control/screenshots/batch-1.png',
      width: 720,
      height: 1280,
      displayId: 0,
      rotation: 0,
      screenWidth: 1080,
      screenHeight: 1920,
      scaleX: 1.5,
      scaleY: 1.5,
    },
  });
  assert.ok(!output.stdout.includes('secret-frame'));
  assert.ok(!output.stdout.includes('secret-session'));
});

test('batch supports --no-screenshot, --no-wait, empty screenshot batch, wait endings, and explicit timeout', () => {
  assert.deepEqual(parseArgs(['batch', '[]']), {
    command: 'batch',
    args: { actions: [{ command: 'screenshot', args: {}, timeoutMs: 10000 }] },
    timeoutMs: 10000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([{ command: 'press', action: 'back' }]), '--no-wait']), {
    command: 'batch',
    args: {
      actions: [
        { command: 'press', args: { action: 'back' }, timeoutMs: 10000 },
        { command: 'screenshot', args: {}, timeoutMs: 10000 },
      ],
    },
    timeoutMs: 20000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([{ command: 'type', value: 'hi' }]), '--no-screenshot']), {
    command: 'batch',
    args: { actions: [{ command: 'type', args: { value: 'hi' }, timeoutMs: 10000 }] },
    timeoutMs: 10000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([{ command: 'wait', quietMs: 700 }])]), {
    command: 'batch',
    args: {
      actions: [
        { command: 'wait', args: { idle: true, quietMs: 700 }, timeoutMs: 30000 },
        { command: 'screenshot', args: {}, timeoutMs: 10000 },
      ],
    },
    timeoutMs: 40000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([
    { command: 'long-press', x: 5, y: 6, durationMs: 700, timeoutMs: 5000 },
    { command: 'swipe', x1: 1, y1: 2, x2: 3, y2: 4, durationMs: 400 },
    { command: 'wait' },
  ]), '--no-screenshot', '--timeout-ms', '42000']), {
    command: 'batch',
    args: {
      actions: [
        { command: 'long-press', args: { x: 5, y: 6, durationMs: 700 }, timeoutMs: 5000 },
        { command: 'swipe', args: { x1: 1, y1: 2, x2: 3, y2: 4, durationMs: 400 }, timeoutMs: 10000 },
        { command: 'wait', args: { idle: true, quietMs: 500 }, timeoutMs: 30000 },
      ],
    },
    timeoutMs: 42000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([
    { command: 'intent', package: 'com.android.settings' },
  ])]), {
    command: 'batch',
    args: {
      actions: [
        { command: 'intent', args: { package: 'com.android.settings' }, timeoutMs: 45000 },
        { command: 'wait', args: { idle: true, quietMs: 300 }, timeoutMs: 10000 },
        { command: 'screenshot', args: {}, timeoutMs: 10000 },
      ],
    },
    timeoutMs: 65000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([
    { command: 'intent', package: 'com.android.settings', mainScreen: true },
  ])]), {
    command: 'batch',
    args: {
      actions: [
        { command: 'intent', args: { package: 'com.android.settings', hidden: false }, timeoutMs: 10000 },
        { command: 'wait', args: { idle: true, quietMs: 300 }, timeoutMs: 10000 },
        { command: 'screenshot', args: {}, timeoutMs: 10000 },
      ],
    },
    timeoutMs: 30000,
  });
  assert.deepEqual(parseArgs(['batch', JSON.stringify([
    { command: 'intent', package: 'com.android.settings', mainScreen: false },
  ]), '--no-screenshot']), {
    command: 'batch',
    args: {
      actions: [
        { command: 'intent', args: { package: 'com.android.settings' }, timeoutMs: 45000 },
      ],
    },
    timeoutMs: 45000,
  });
});

test('batch intent uses virtual-screen timeout budget by default and main-screen budget when mainScreen is true', () => {
  const virtualBatch = parseArgs(['batch', JSON.stringify([
    { command: 'intent', package: 'com.example' },
    { command: 'press', action: 'back' },
  ]), '--no-screenshot']);
  assert.equal(virtualBatch.args.actions[0].timeoutMs, 45000);
  assert.equal(virtualBatch.timeoutMs, 55000);

  const mainBatch = parseArgs(['batch', JSON.stringify([
    { command: 'intent', package: 'com.example', mainScreen: true },
    { command: 'press', action: 'back' },
  ]), '--no-screenshot']);
  assert.equal(mainBatch.args.actions[0].timeoutMs, 10000);
  assert.equal(mainBatch.timeoutMs, 20000);
});

test('batch validates action count, schemas, fields, and total timeout limits', () => {
  const twentyOne = Array.from({ length: 21 }, () => ({ command: 'editor-action', timeoutMs: 1000 }));
  for (const args of [
    ['batch'],
    ['batch', '[]', 'extra'],
    ['batch', 'not-json'],
    ['batch', '{}'],
    ['batch', '[]', '--no-screenshot'],
    ['batch', JSON.stringify(twentyOne), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'type', value: 'hi', timeoutMs: 120000 }])],
    ['batch', JSON.stringify([null]), '--no-screenshot'],
    ['batch', JSON.stringify([[]]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'screenshot' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'click' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'tap', x: 1, y: 2, screenshotId: 'frame-1' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'tap', x: 1.5, y: 2 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'tap', x: -1, y: 2 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'tap', x: '1', y: 2 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'long-press', x: 1, y: 2, durationMs: 5001 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'swipe', x1: 1, y1: 2, x2: 3, y2: 100001 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'type', value: 123 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'editor-action', extra: true }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'press', action: 'power' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', uri: 'https://example.com', package: 'com.example' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', package: 'com.example', hidden: true }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', package: 'com.example', hidden: false }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', package: 'com.example', mainScreen: 'true' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', package: '' }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', action: 'x', categories: [1] }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'intent', action: 'x', extras: { nested: {} } }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'wait', quietMs: 49 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'wait', quietMs: 1000, timeoutMs: 500 }]), '--no-screenshot'],
    ['batch', JSON.stringify([{ command: 'editor-action', timeoutMs: 0 }]), '--no-screenshot'],
  ]) {
    assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' }, args.join(' '));
  }
});

test('stripPrivateFields strips nested private metadata while preserving screen geometry and application data', () => {
  const application = { id: 'document-id', path: '/documents/report', screenshotId: 'user-text' };
  const input = {
    id: 'top-id',
    owner: 'top-owner',
    screenshotId: 'top-frame',
    screen: { screenshotId: 'screen-frame', generation: 'g1', width: 720, height: 1280 },
    results: [
      {
        command: 'intent',
        id: 'item-id',
        requestId: 'req-1',
        args: { screenshotId: 'arg-frame', extras: application },
        result: {
          screenshotId: 'res-frame',
          inputOwner: 'private-owner',
          inputLease: 'private-lease',
          inputDeadline: 999,
          targetGeneration: 'tg',
          connectionGeneration: 'cg',
          launched: true,
          extras: application,
          screen: { screenshotId: 'nested-frame', width: 720, height: 1280 },
        },
      },
      {
        command: 'screenshot',
        result: {
          screenshotId: 'frame-2',
          sessionId: 'sess-1',
          conversationId: 'conv-1',
          path: '/device-control/screenshots/frame-2.png',
          width: 720,
          height: 1280,
          displayId: 4,
          rotation: 0,
          screenWidth: 1080,
          screenHeight: 1920,
          scaleX: 1.5,
          scaleY: 1.5,
        },
      },
    ],
  };
  assert.deepEqual(stripPrivateFields(input), {
    screen: { width: 720, height: 1280 },
    results: [
      {
        command: 'intent',
        args: { extras: application },
        result: {
          launched: true,
          extras: application,
          screen: { width: 720, height: 1280 },
        },
      },
      {
        command: 'screenshot',
        result: {
          path: '/device-control/screenshots/frame-2.png',
          width: 720,
          height: 1280,
          displayId: 4,
          rotation: 0,
          screenWidth: 1080,
          screenHeight: 1920,
          scaleX: 1.5,
          scaleY: 1.5,
        },
      },
    ],
  });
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
    ['apps', '--hidden'], ['apps', '--main-screen'], ['apps', '--package', 'net.waterfox.android.release'],
  ]) assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' });
});
