#!/usr/bin/env node
import { pathToFileURL } from 'node:url';
import { request } from '../../device-control/scripts/control.mjs';

const help = `.agents/skills/schedule/scripts/schedule.mjs COMMAND [OPTIONS]
  list | status
  add (--at ISO_OFFSET_TIMESTAMP | --cron "FIVE FIELDS")
      [--timezone IANA] [--cwd PATH] [--name TEXT] [--timeout-seconds 1..3600]
      (--pi PROMPT | --shell COMMAND | --intent JSON)
  cancel TASK_ID | delete TASK_ID
Intent JSON accepts mode activity, uri, action, data, package,
component, type, categories (strings), and extras (strings, numbers, booleans).
Scheduled intents launch activities on a virtual display.
Output is JSON. Failed commands exit 1. Invalid arguments exit 2.
`;

function usage(message) {
  throw Object.assign(new Error(message), { code: 'INVALID_ARGUMENT' });
}

function validateTimestamp(value) {
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d{1,9})?(Z|[+-](\d{2}):(\d{2}))$/.exec(value);
  if (!match) usage('--at requires an ISO timestamp with an explicit UTC offset');
  const [, year, month, day, hour, minute, second, offset, offsetHour, offsetMinute] = match;
  const leapYear = Number(year) % 4 === 0 && (Number(year) % 100 !== 0 || Number(year) % 400 === 0);
  const days = [31, leapYear ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
  if (Number(month) < 1 || Number(month) > 12 || Number(day) < 1 || Number(day) > days[Number(month) - 1]
      || Number(hour) > 23 || Number(minute) > 59 || Number(second) > 59
      || (offset !== 'Z' && (Number(offsetHour) > 18 || Number(offsetMinute) > 59 || (Number(offsetHour) === 18 && Number(offsetMinute) !== 0)))
      || !Number.isFinite(Date.parse(value))) usage('--at requires a valid ISO timestamp');
}

function parseIntent(value) {
  let intent;
  try { intent = JSON.parse(value); } catch { usage('--intent must contain JSON'); }
  if (intent === null || typeof intent !== 'object' || Array.isArray(intent)) usage('--intent must contain a JSON object');
  const strings = ['uri', 'action', 'data', 'package', 'component', 'type'];
  for (const [key, item] of Object.entries(intent)) {
    if (strings.includes(key)) {
      if (typeof item !== 'string' || !item.trim()) usage(`Intent ${key} must be a nonempty string`);
    } else if (key === 'mode') {
      if (!['activity', 'broadcast', 'service'].includes(item)) usage('Intent mode must be activity, broadcast, or service');
    } else if (key === 'categories') {
      if (!Array.isArray(item) || item.some(category => typeof category !== 'string' || !category.trim())) usage('Intent categories must be nonempty strings');
    } else if (key === 'extras') {
      if (item === null || typeof item !== 'object' || Array.isArray(item)
          || Object.values(item).some(extra => !['string', 'number', 'boolean'].includes(typeof extra) || (typeof extra === 'number' && !Number.isFinite(extra)))) usage('Intent extras must be strings, numbers, or booleans');
    } else usage(`Unknown intent field ${key}`);
  }
  if (!intent.uri && !intent.action && !intent.package && !intent.component) usage('Intent requires uri, action, package, or component');
  if (intent.uri && Object.keys(intent).some(key => !['uri', 'mode'].includes(key))) usage('Use an intent URI or separate intent fields');
  return intent;
}

export function parseArgs(argv) {
  if (!argv.length || (argv.length === 1 && ['--help', '-h', 'help'].includes(argv[0]))) return { help: true };
  const [operation, ...tokens] = argv;
  const args = { operation };
  if (['list', 'status'].includes(operation)) {
    if (tokens.length) usage(`${operation} does not accept arguments`);
  } else if (['cancel', 'delete'].includes(operation)) {
    if (tokens.length !== 1 || !tokens[0].trim()) usage(`${operation} requires a task ID`);
    if (tokens[0].length !== 22 || !/^[A-Za-z0-9_-]{21}[AQgw]$/.test(tokens[0])) usage(`${operation} requires a canonical task ID`);
    args.id = tokens[0];
  } else if (operation === 'add') {
    const values = {};
    const options = ['at', 'cron', 'timezone', 'cwd', 'name', 'timeout-seconds', 'pi', 'shell', 'intent'];
    for (let i = 0; i < tokens.length; i += 2) {
      const option = tokens[i];
      if (!option.startsWith('--') || !options.includes(option.slice(2))) usage(`Unknown option ${option}`);
      const key = option.slice(2);
      if (Object.hasOwn(values, key)) usage(`Duplicate option ${option}`);
      const value = tokens[i + 1];
      if (value === undefined || value.startsWith('--') || !value.trim()) usage(`Missing value for ${option}`);
      values[key] = value;
    }
    if (Number(values.at !== undefined) + Number(values.cron !== undefined) !== 1) usage('Use exactly one of --at or --cron');
    const actions = ['pi', 'shell', 'intent'].filter(key => values[key] !== undefined);
    if (actions.length !== 1) usage('Use exactly one of --pi, --shell, or --intent');
    if (values.at !== undefined) { validateTimestamp(values.at); args.at = values.at; }
    if (values.cron !== undefined) {
      const fields = values.cron.trim().split(/\s+/);
      if (fields.length !== 5 || fields.some(field => !/^[\d*,/\-]+$/.test(field))) usage('--cron requires five numeric cron fields');
      args.cron = fields.join(' ');
    }
    if (values.timezone !== undefined) {
      try { new Intl.DateTimeFormat('en', { timeZone: values.timezone }); } catch { usage('--timezone requires a valid IANA timezone'); }
      args.timezone = values.timezone;
    }
    args.cwd = values.cwd ?? process.cwd();
    if (values.name !== undefined) args.name = values.name;
    if (values['timeout-seconds'] !== undefined) {
      const timeout = values['timeout-seconds'];
      if (!/^\d+$/.test(timeout) || Number(timeout) < 1 || Number(timeout) > 3600) usage('--timeout-seconds must be an integer between 1 and 3600');
      args.timeoutSeconds = Number(timeout);
    }
    const type = actions[0];
    args.action = type === 'intent' ? { type, intent: parseIntent(values.intent) }
      : type === 'pi' ? { type, prompt: values.pi } : { type, command: values.shell };
  } else usage(`Unknown command ${operation}`);
  return { command: 'schedule', args, timeoutMs: 10000 };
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
