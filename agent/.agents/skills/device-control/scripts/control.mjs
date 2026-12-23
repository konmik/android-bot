#!/usr/bin/env node
import net from 'node:net';
import { randomUUID } from 'node:crypto';
import { pathToFileURL } from 'node:url';

const pressActions = ['back', 'home', 'recents', 'notifications', 'quick-settings'];
const intentStringFields = ['uri', 'action', 'data', 'package', 'component', 'type'];
const intentFields = [...intentStringFields, 'categories', 'extras'];
const batchActionKeys = {
  tap: ['command', 'x', 'y', 'timeoutMs'],
  'long-press': ['command', 'x', 'y', 'durationMs', 'timeoutMs'],
  swipe: ['command', 'x1', 'y1', 'x2', 'y2', 'durationMs', 'timeoutMs'],
  type: ['command', 'value', 'timeoutMs'],
  'editor-action': ['command', 'timeoutMs'],
  press: ['command', 'action', 'timeoutMs'],
  intent: ['command', ...intentFields, 'mainScreen', 'timeoutMs'],
  wait: ['command', 'quietMs', 'timeoutMs'],
};

const definitions = {
  apps: { query: 'string' },
  status: {},
  type: { value: 'string' },
  'editor-action': {},
  tap: {},
  'long-press': { 'duration-ms': 'duration' },
  swipe: { 'duration-ms': 'duration' },
  press: {},
  intent: { action: 'string', data: 'string', package: 'string', component: 'string', type: 'string', categories: 'array', extras: 'object', 'main-screen': 'boolean' },
  wait: { 'quiet-ms': 'duration' },
  batch: { 'no-screenshot': 'boolean', 'no-wait': 'boolean' },
  screenshot: {},
  release: {},
};

export const help = `.agents/skills/device-control/scripts/control.mjs COMMAND [OPTIONS]
  apps [--query TEXT]
  status | screenshot | release
  type TEXT | type --value TEXT
  editor-action
  tap X Y
  long-press X Y [--duration-ms 700]
  swipe X1 Y1 X2 Y2 [--duration-ms 400]
  press back|home|recents|notifications|quick-settings
  intent URI [--main-screen] | intent [--action ACTION] [--data URI] [--package PACKAGE]
         [--component COMPONENT] [--type MIME] [--categories JSON] [--extras JSON] [--main-screen]
  wait idle [--quiet-ms 500]
  batch JSON_ACTIONS [--no-screenshot] [--no-wait]
Coordinates use the latest screenshot for this session.
intent launches apps on a virtual screen by default (45000 ms timeout); pass --main-screen to open on the main screen (10000 ms timeout).
screenshot and batch attach the PNG screenshot image directly to the bash output.
batch executes up to 20 sequential actions, waits for idle, and captures one final screenshot by default.
All commands accept --timeout-ms 1..120000. Wait defaults to 30000 ms, virtual-screen intent to 45000 ms, others to 10000 ms.
Output is JSON. A failed command exits nonzero.
`;

function failure(code, message) {
  return Object.assign(new Error(message), { code });
}

function usage(message) {
  throw failure('INVALID_ARGUMENT', message);
}

function integer(value, label, min, max, allowString = false) {
  const num = allowString && typeof value === 'string' && /^\d+$/.test(value) ? Number(value) : value;
  if (typeof num !== 'number' || !Number.isSafeInteger(num) || num < min || num > max) {
    usage(`${label} must be an integer between ${min} and ${max}`);
  }
  return num;
}

function parseJson(value, kind, option) {
  let parsed;
  try { parsed = JSON.parse(value); } catch { usage(`${option} must contain JSON`); }
  if (kind === 'array' ? !Array.isArray(parsed) : parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    usage(`${option} must contain a JSON ${kind}`);
  }
  return parsed;
}

function defaultTimeoutMs(command, args) {
  if (command === 'wait') return 30000;
  if (command === 'intent' && args.hidden !== false) return 45000;
  return 10000;
}

function validateIntent(args) {
  for (const field of intentStringFields) {
    if (args[field] !== undefined && (typeof args[field] !== 'string' || !args[field])) usage(`Intent ${field} must be a nonempty string`);
  }
  if (args.uri !== undefined && Object.keys(args).some(key => key !== 'uri' && key !== 'hidden')) usage('Use an intent URI or intent options');
  if (!args.uri && !args.action && !args.package && !args.component) usage('intent requires a URI, action, package, or component');
  if (args.categories !== undefined && (!Array.isArray(args.categories) || args.categories.some(v => typeof v !== 'string' || !v))) {
    usage('Intent categories must be nonempty strings');
  }
  if (args.extras !== undefined && (
    args.extras === null || typeof args.extras !== 'object' || Array.isArray(args.extras) ||
    Object.values(args.extras).some(v => v === null || !['string', 'number', 'boolean'].includes(typeof v) || (typeof v === 'number' && !Number.isFinite(v)))
  )) usage('Intent extras must be strings, numbers, or booleans');
}

function normalizeBatchAction(item) {
  if (!item || typeof item !== 'object' || Array.isArray(item)) usage('Each batch action must be an object');
  const { command } = item;
  const allowed = typeof command === 'string' && Object.hasOwn(batchActionKeys, command) ? batchActionKeys[command] : null;
  if (!allowed) usage(`Unknown batch command ${command}`);
  for (const key of Object.keys(item)) {
    if (!allowed.includes(key)) usage(`Unknown property ${key} for ${command}`);
  }
  const args = {};
  if (command === 'tap' || command === 'long-press') {
    args.x = integer(item.x, 'Coordinate', 0, 100000);
    args.y = integer(item.y, 'Coordinate', 0, 100000);
    if (command === 'long-press' && item.durationMs !== undefined) args.durationMs = integer(item.durationMs, 'durationMs', 1, 5000);
  } else if (command === 'swipe') {
    for (const key of ['x1', 'y1', 'x2', 'y2']) args[key] = integer(item[key], 'Coordinate', 0, 100000);
    if (item.durationMs !== undefined) args.durationMs = integer(item.durationMs, 'durationMs', 1, 5000);
  } else if (command === 'type') {
    if (typeof item.value !== 'string') usage('type requires a string value');
    args.value = item.value;
  } else if (command === 'press') {
    if (typeof item.action !== 'string' || !pressActions.includes(item.action)) usage('Unsupported device action');
    args.action = item.action;
  } else if (command === 'intent') {
    for (const key of intentFields) if (item[key] !== undefined) args[key] = item[key];
    if (item.mainScreen !== undefined) {
      if (typeof item.mainScreen !== 'boolean') usage('Intent mainScreen must be a boolean');
      if (item.mainScreen === true) args.hidden = false;
    }
    validateIntent(args);
  } else if (command === 'wait') {
    args.idle = true;
    args.quietMs = item.quietMs === undefined ? 500 : integer(item.quietMs, 'quietMs', 50, 10000);
  }
  const timeoutMs = item.timeoutMs === undefined ? defaultTimeoutMs(command, args) : integer(item.timeoutMs, 'timeoutMs', 1, 120000);
  if (command === 'wait' && args.quietMs > timeoutMs) usage('quietMs cannot exceed timeoutMs');
  return { command, args, timeoutMs };
}

function buildBatchRequest(positionals, args, timeoutMs) {
  if (positionals.length !== 1) usage('batch requires a JSON array of actions');
  const parsedActions = parseJson(positionals.shift(), 'array', 'batch');
  if (parsedActions.length > 20) usage('batch accepts at most 20 actions');
  const batch = parsedActions.map(normalizeBatchAction);
  if (!args.noScreenshot) {
    if (batch.length && !args.noWait && batch.at(-1).command !== 'wait') {
      batch.push({ command: 'wait', args: { idle: true, quietMs: 300 }, timeoutMs: 10000 });
    }
    batch.push({ command: 'screenshot', args: {}, timeoutMs: 10000 });
  }
  if (!batch.length) usage('Batch must contain at least one action');
  const totalTimeoutMs = batch.reduce((total, action) => total + action.timeoutMs, 0);
  if (totalTimeoutMs > 120000) usage('Batch actions must fit within a 120000 ms timeout');
  return { command: 'batch', args: { actions: batch }, timeoutMs: timeoutMs ?? totalTimeoutMs };
}

export function parseArgs(argv) {
  if (argv.length === 0 || (argv.length === 1 && ['--help', '-h', 'help'].includes(argv[0]))) return { help: true };
  const [command, ...tokens] = argv;
  if (!Object.hasOwn(definitions, command)) usage(`Unknown command ${command}`);
  const definition = definitions[command];
  const args = {};
  const positionals = [];
  const seen = new Set();
  let timeoutMs;
  let literal = false;
  for (let i = 0; i < tokens.length; i++) {
    const token = tokens[i];
    if (token === '--' && !literal) { literal = true; continue; }
    if (literal || !token.startsWith('--')) { positionals.push(token); continue; }
    const option = token.slice(2);
    const kind = option === 'timeout-ms' ? 'timeout' : definition[option];
    if (kind === undefined) usage(`Unknown option ${token} for ${command}`);
    if (seen.has(option)) usage(`Duplicate option ${token}`);
    seen.add(option);
    const value = kind === 'boolean' ? true : tokens[++i];
    if (value === undefined || (typeof value === 'string' && value.startsWith('--'))) usage(`Missing value for ${token}`);
    const key = option.replace(/-([a-z])/g, (_, letter) => letter.toUpperCase());
    if (kind === 'timeout') timeoutMs = integer(value, token, 1, 120000, true);
    else if (kind === 'duration') args[key] = integer(value, token, option === 'quiet-ms' ? 50 : 1, option === 'quiet-ms' ? 10000 : 5000, true);
    else if (kind === 'object' || kind === 'array') args[key] = parseJson(value, kind, token);
    else {
      if (value === '' && option !== 'value' && option !== 'query') usage(`${token} cannot be empty`);
      args[key] = value;
    }
  }
  if (command === 'batch') return buildBatchRequest(positionals, args, timeoutMs);
  if (command === 'type') {
    if (args.value !== undefined && positionals.length) usage('Use either positional text or --value');
    if (args.value === undefined) {
      if (positionals.length !== 1) usage('type requires a text value');
      args.value = positionals.shift();
    }
  } else if (command === 'tap' || command === 'long-press') {
    if (positionals.length !== 2) usage('Two screenshot coordinates are required');
    [args.x, args.y] = positionals.splice(0).map(v => integer(v, 'Coordinate', 0, 100000, true));
  } else if (command === 'swipe') {
    if (positionals.length !== 4) usage('swipe requires four coordinates');
    [args.x1, args.y1, args.x2, args.y2] = positionals.splice(0).map(v => integer(v, 'Coordinate', 0, 100000, true));
  } else if (command === 'press') {
    if (positionals.length !== 1 || !pressActions.includes(positionals[0])) usage('Unsupported device action');
    args.action = positionals.shift();
  } else if (command === 'intent') {
    if (args.mainScreen) {
      delete args.mainScreen;
      args.hidden = false;
    }
    if (positionals.length) {
      if (positionals.length !== 1 || Object.keys(args).some(key => key !== 'hidden')) usage('Use an intent URI or intent options');
      args.uri = positionals.shift();
    }
    validateIntent(args);
  } else if (command === 'wait') {
    if (positionals.length !== 1 || positionals.shift() !== 'idle') usage('Only wait idle is available');
    args.idle = true;
    args.quietMs ??= 500;
  }
  if (positionals.length) usage(`Unexpected argument ${positionals[0]}`);
  timeoutMs ??= defaultTimeoutMs(command, args);
  if (args.quietMs > timeoutMs) usage('--quiet-ms cannot exceed --timeout-ms');
  return { command, args, timeoutMs };
}

const maxBytes = 4 * 1024 * 1024;

export function request(input, { socketPath = process.env.PHONE_SOCKET, owner = process.env.PHONE_OWNER, signal } = {}) {
  if (!socketPath || !owner) return Promise.reject(failure('UNAVAILABLE', 'PHONE_SOCKET and PHONE_OWNER are required'));
  const payload = { id: randomUUID(), owner, ...input };
  const encoded = JSON.stringify(payload) + '\n';
  if (Buffer.byteLength(encoded) > 65536) return Promise.reject(failure('REQUEST_TOO_LARGE', 'Request exceeds the size limit'));
  return new Promise((resolve, reject) => {
    const socket = net.createConnection(socketPath);
    let chunks = [];
    let size = 0;
    let settled = false;
    const finish = (error, response) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      signal?.removeEventListener('abort', abort);
      socket.destroy();
      if (error) reject(error); else resolve(response);
    };
    const abort = () => finish(failure('CANCELLED', 'Device command cancelled'));
    const timer = setTimeout(() => finish(failure('TIMEOUT', 'Device command timed out')), input.timeoutMs + 1000);
    signal?.addEventListener('abort', abort, { once: true });
    if (signal?.aborted) { abort(); return; }
    socket.on('connect', () => socket.write(encoded));
    socket.on('error', error => finish(failure('UNAVAILABLE', error.message)));
    socket.on('end', () => finish(failure('INVALID_RESPONSE', 'Bridge closed before a complete response')));
    socket.on('data', chunk => {
      size += chunk.length;
      if (size > maxBytes) { finish(failure('RESPONSE_TOO_LARGE', 'Response exceeds the size limit')); return; }
      chunks.push(chunk);
      if (chunk.indexOf(10) === -1) return;
      try {
        const response = JSON.parse(Buffer.concat(chunks).toString('utf8').split('\n', 1)[0]);
        if (!response || response.id !== payload.id || typeof response.ok !== 'boolean' || (!response.ok && (typeof response.error?.code !== 'string' || typeof response.error?.message !== 'string'))) {
          throw new Error('Unexpected response shape or request ID');
        }
        const { id, ...result } = response;
        finish(null, result);
      } catch (error) { finish(failure('INVALID_RESPONSE', error.message)); }
    });
  });
}

export function stripPrivateFields(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return value;
  const { id, screenshotId, owner, requestId, sessionId, conversationId, inputOwner, inputLease, inputDeadline,
    generation, targetGeneration, connectionGeneration, ...result } = value;
  if (value.screen) result.screen = stripPrivateFields(value.screen);
  if (value.args) result.args = stripPrivateFields(value.args);
  if (value.result) result.result = stripPrivateFields(value.result);
  if (Array.isArray(value.results)) result.results = value.results.map(stripPrivateFields);
  return result;
}

async function main() {
  const controller = new AbortController();
  const cancel = () => controller.abort();
  process.once('SIGINT', cancel);
  process.once('SIGTERM', cancel);
  try {
    const parsed = parseArgs(process.argv.slice(2));
    if (parsed.help) { process.stdout.write(help); return; }
    const response = await request(parsed, { signal: controller.signal });
    if (response.ok) response.result = stripPrivateFields(response.result);
    else if (response.error.details) response.error = { ...response.error, details: stripPrivateFields(response.error.details) };
    process.stdout.write(JSON.stringify(response) + '\n');
    if (!response.ok) process.exitCode = 1;
  } catch (error) {
    process.stdout.write(JSON.stringify({ ok: false, error: { code: error.code ?? 'FAILED', message: error.message } }) + '\n');
    process.exitCode = error.code === 'INVALID_ARGUMENT' ? 2 : 1;
  } finally {
    process.removeListener('SIGINT', cancel);
    process.removeListener('SIGTERM', cancel);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
