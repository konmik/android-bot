#!/usr/bin/env node
import { pathToFileURL } from 'node:url';
import { request } from '../../device-control/scripts/control.mjs';

const help = `.agents/skills/notify-user/scripts/notify.mjs --title TITLE --body BODY [--bot ID]
Send an Android notification through the app. Output is JSON.
Failed commands exit 1. Invalid arguments exit 2.
`;

function usage(message) {
  throw Object.assign(new Error(message), { code: 'INVALID_ARGUMENT' });
}

export function parseArgs(argv) {
  if (!argv.length || (argv.length === 1 && ['--help', '-h', 'help'].includes(argv[0]))) return { help: true };
  const args = {};
  for (let i = 0; i < argv.length; i += 2) {
    const option = argv[i];
    if (!['--title', '--body', '--bot'].includes(option)) usage(`Unknown option ${option}`);
    const key = option.slice(2);
    if (Object.hasOwn(args, key)) usage(`Duplicate option ${option}`);
    const value = argv[i + 1];
    if (typeof value !== 'string' || !value.trim() || (key !== 'bot' && value.startsWith('--'))) usage(`Missing value for ${option}`);
    args[key] = value;
  }
  if (!args.title || !args.body) usage('--title and --body are required');
  return { command: 'notification', args, timeoutMs: 10000 };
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
