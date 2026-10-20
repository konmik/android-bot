#!/usr/bin/env node
import { pathToFileURL } from 'node:url';
import { request } from '../../device-control/scripts/phone.mjs';

const help = `.agents/skills/control-bot/scripts/projects.mjs COMMAND [OPTIONS]
  list
  create --name NAME --folder FOLDER
  delete PROJECT_ID
Output is JSON. Creation leaves the current chat selected.
Deletion stops its schedules and removes the project and its folder.
Failed commands exit 1. Invalid arguments exit 2.
`;

function usage(message) {
  throw Object.assign(new Error(message), { code: 'INVALID_ARGUMENT' });
}

export function parseArgs(argv) {
  if (!argv.length || (argv.length === 1 && ['--help', '-h', 'help'].includes(argv[0]))) return { help: true };
  const [operation, ...tokens] = argv;
  const args = { operation };
  if (operation === 'list') {
    if (tokens.length) usage('list does not accept arguments');
  } else if (operation === 'create') {
    for (let i = 0; i < tokens.length; i += 2) {
      const option = tokens[i];
      if (!['--name', '--folder'].includes(option)) usage(`Unknown option ${option}`);
      const key = option.slice(2);
      if (Object.hasOwn(args, key)) usage(`Duplicate option ${option}`);
      const value = tokens[i + 1];
      if (value === undefined || value.startsWith('--') || !value.trim()) usage(`Missing value for ${option}`);
      args[key] = value.trim();
    }
    if (!args.name || !args.folder) usage('create requires --name and --folder');
    if (['.', '..'].includes(args.folder) || /[/\\\x00-\x1f\x7f]/.test(args.folder)) usage('--folder requires a single folder name');
  } else if (operation === 'delete') {
    if (tokens.length !== 1 || !tokens[0].trim() || tokens[0].startsWith('-')) usage('delete requires a project ID');
    args.id = tokens[0];
  } else usage(`Unknown command ${operation}`);
  return { command: 'projects', args, timeoutMs: operation === 'delete' ? 30000 : 10000 };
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
