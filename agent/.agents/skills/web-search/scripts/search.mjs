#!/usr/bin/env node
import { pathToFileURL } from 'node:url';
import { request } from '../../device-control/scripts/phone.mjs';

const help = 'Usage: search.mjs "query" (1-128 characters). Output is JSON. Configure search engines in app settings.\n';

export function parseArgs(argv) {
  if (argv.length === 1 && ['--help', '-h'].includes(argv[0])) return { help: true };
  if (argv.length !== 1 || !argv[0].trim() || [...argv[0]].length > 128) {
    throw Object.assign(new Error(help.trim()), { code: 'INVALID_ARGUMENT' });
  }
  return { command: 'search', args: { query: argv[0] }, timeoutMs: 120000 };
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
