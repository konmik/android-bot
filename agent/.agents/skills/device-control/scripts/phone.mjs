#!/usr/bin/env node
import net from 'node:net';
import { randomUUID } from 'node:crypto';
import { pathToFileURL } from 'node:url';

const selectors = { ref: 'ref', text: 'text', description: 'description', 'resource-id': 'resourceId' };
const definitions = {
  status: {},
  screen: { bounds: 'boolean', since: 'string' },
  find: { ...selectors },
  click: { ...selectors },
  'long-click': { ...selectors },
  type: { ...selectors, value: 'string' },
  'editor-action': { ...selectors },
  tap: { ...selectors },
  'long-press': { ...selectors, 'duration-ms': 'duration' },
  swipe: { 'duration-ms': 'duration' },
  scroll: { ...selectors, direction: 'string', 'max-scrolls': 'count', 'until-text': 'string', until: 'object' },
  press: {},
  intent: { action: 'string', data: 'string', package: 'string', component: 'string', type: 'string', categories: 'array', extras: 'object', hidden: 'boolean' },
  wait: { ...selectors, 'quiet-ms': 'duration' },
  screenshot: {},
  release: {},
};

export const help = `.agents/skills/device-control/scripts/phone.mjs COMMAND [OPTIONS]
  status | screen [--bounds] [--since SNAPSHOT] | release
  find | click | long-click SELECTOR
  type TEXT SELECTOR | type --value TEXT SELECTOR
  editor-action SELECTOR
  tap X Y | tap SELECTOR
  long-press X Y [--duration-ms 700] | long-press SELECTOR
  swipe X1 Y1 X2 Y2 [--duration-ms 400]
  scroll [bottom] [SELECTOR] [--direction down|up|left|right]
         [--max-scrolls 50] [--until-text TEXT | --until SELECTOR_JSON]
  press back|home|recents|notifications|quick-settings
  intent URI [--hidden] | intent [--action ACTION] [--data URI] [--package PACKAGE]
         [--component COMPONENT] [--type MIME] [--categories JSON] [--extras JSON] [--hidden]
  wait idle [--quiet-ms 500] | wait SELECTOR
  screenshot
SELECTOR: --ref REF | --text TEXT | --description TEXT | --resource-id ID
All commands accept --timeout-ms 1..120000. Wait defaults to 30000 ms.
Scrolling to a target or bottom defaults to 60000 ms. Hidden launch defaults to 45000 ms.
Other commands default to 10000 ms.
Output is a JSON response. A failed command exits nonzero.
Use accessibility through phone first. ADB is a backup when accessibility is insufficient.
Hidden launch requires ADB setup and accessibility access. Later commands target the hidden display.
If hidden launch fails, preserve the main screen and report the blocker.
Selecting the app in recent apps transfers it to the main screen and stops hidden control.
`;

function failure(code, message) {
  return Object.assign(new Error(message), { code });
}

function usage(message) {
  throw failure('INVALID_ARGUMENT', message);
}

function integer(value, label, min, max) {
  if (!/^\d+$/.test(value) || !Number.isSafeInteger(Number(value)) || Number(value) < min || Number(value) > max) {
    usage(`${label} must be an integer between ${min} and ${max}`);
  }
  return Number(value);
}

function parseJson(value, kind, option) {
  let parsed;
  try { parsed = JSON.parse(value); } catch { usage(`${option} must contain JSON`); }
  if (kind === 'array' ? !Array.isArray(parsed) : parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    usage(`${option} must contain a JSON ${kind}`);
  }
  return parsed;
}

function validateSelector(selector) {
  const entries = Object.entries(selector);
  if (entries.length === 0) usage('An element selector is required');
  for (const [key, value] of entries) {
    if (!Object.values(selectors).includes(key) || typeof value !== 'string' || value.length === 0) usage('Invalid element selector');
  }
  if (selector.ref !== undefined && entries.length !== 1) usage('--ref cannot be combined with another selector');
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
    const key = selectors[option] ?? option.replace(/-([a-z])/g, (_, letter) => letter.toUpperCase());
    if (kind === 'timeout') timeoutMs = integer(value, token, 1, 120000);
    else if (kind === 'duration') args[key] = integer(value, token, option === 'quiet-ms' ? 50 : 1, option === 'quiet-ms' ? 10000 : 5000);
    else if (kind === 'count') args[key] = integer(value, token, 1, 200);
    else if (kind === 'object' || kind === 'array') args[key] = parseJson(value, kind, token);
    else {
      if (value === '' && option !== 'value') usage(`${token} cannot be empty`);
      args[key] = value;
    }
  }
  const selector = Object.fromEntries(Object.values(selectors).filter(key => args[key] !== undefined).map(key => [key, args[key]]));
  if (Object.keys(selector).length) validateSelector(selector);
  const requireSelector = () => validateSelector(selector);
  if (['find', 'click', 'long-click', 'editor-action', 'type'].includes(command)) requireSelector();
  if (command === 'type') {
    if (args.value !== undefined && positionals.length) usage('Use either positional text or --value');
    if (args.value === undefined) {
      if (positionals.length !== 1) usage('type requires a text value');
      args.value = positionals.shift();
    }
  }
  if (command === 'screen' && args.bounds !== undefined) {
    args.includeBounds = args.bounds;
    delete args.bounds;
  }
  if (['tap', 'long-press'].includes(command)) {
    if (positionals.length) {
      if (Object.keys(selector).length || positionals.length !== 2) usage('Use coordinates or an element selector');
      [args.x, args.y] = positionals.splice(0).map(value => integer(value, 'Coordinate', 0, 100000));
    } else requireSelector();
  }
  if (command === 'swipe') {
    if (positionals.length !== 4) usage('swipe requires four coordinates');
    [args.x1, args.y1, args.x2, args.y2] = positionals.splice(0).map(value => integer(value, 'Coordinate', 0, 100000));
  }
  if (command === 'scroll') {
    if (positionals[0] === 'bottom') { args.bottom = true; positionals.shift(); }
    args.direction ??= 'down';
    if (!['down', 'up', 'left', 'right'].includes(args.direction)) usage('Unsupported scroll direction');
    if (args.untilText !== undefined) {
      if (args.until !== undefined) usage('Use --until or --until-text');
      args.until = { text: args.untilText };
      delete args.untilText;
    }
    if (args.until !== undefined) validateSelector(args.until);
  }
  if (command === 'press') {
    if (positionals.length !== 1 || !['back', 'home', 'recents', 'notifications', 'quick-settings'].includes(positionals[0])) usage('Unsupported device action');
    args.action = positionals.shift();
  }
  if (command === 'intent') {
    if (positionals.length) {
      if (positionals.length !== 1 || Object.keys(args).some(key => key !== 'hidden')) usage('Use an intent URI or intent options');
      args.uri = positionals.shift();
    }
    if (!args.uri && !args.action && !args.package && !args.component) usage('intent requires a URI, action, package, or component');
    if (args.categories && args.categories.some(value => typeof value !== 'string' || !value)) usage('Intent categories must be nonempty strings');
    if (args.extras && Object.values(args.extras).some(value => value === null || !['string', 'number', 'boolean'].includes(typeof value) || (typeof value === 'number' && !Number.isFinite(value)))) usage('Intent extras must be strings, numbers, or booleans');
  }
  if (command === 'wait') {
    if (positionals[0] === 'idle') {
      positionals.shift();
      if (Object.keys(selector).length) usage('wait idle cannot include an element selector');
      args.idle = true;
      args.quietMs ??= 500;
    } else {
      requireSelector();
      if (args.quietMs !== undefined) usage('--quiet-ms requires wait idle');
    }
  }
  if (positionals.length) usage(`Unexpected argument ${positionals[0]}`);
  timeoutMs ??= command === 'wait' ? 30000 : command === 'scroll' && (args.bottom || args.until) ? 60000 : command === 'intent' && args.hidden ? 45000 : 10000;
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
      const index = chunk.indexOf(10);
      if (index === -1) return;
      try {
        const response = JSON.parse(Buffer.concat(chunks).toString('utf8').split('\n', 1)[0]);
        if (!response || response.id !== payload.id || typeof response.ok !== 'boolean' || (!response.ok && (typeof response.error?.code !== 'string' || typeof response.error?.message !== 'string'))) {
          throw new Error('Unexpected response shape or request ID');
        }
        finish(null, response);
      } catch (error) { finish(failure('INVALID_RESPONSE', error.message)); }
    });
  });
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
