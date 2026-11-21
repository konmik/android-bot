#!/usr/bin/env node
import { spawn } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { request } from '../../device-control/scripts/phone.mjs';

const help = 'Usage: search.mjs "query" (1-128 characters). Output is JSON. Configure search engines in app settings.\n';
const searchFailed = 'Web search failed. Check search settings and the network.';

function failure(code, message) {
  return Object.assign(new Error(message), { code });
}

export function parseArgs(argv) {
  if (argv.length === 1 && ['--help', '-h'].includes(argv[0])) return { help: true };
  if (argv.length !== 1) throw failure('INVALID_ARGUMENT', help.trim());
  const [query] = argv;
  if (/^[\p{Z}\t-\r\u001c-\u001f]*$/u.test(query) || [...query].length > 128) {
    throw failure('invalid_arguments', 'Search requires a query of 1 to 128 characters.');
  }
  return { query };
}

async function runWorker(input, signal) {
  const limit = 65_537;
  const child = spawn('/opt/search/python/bin/python3', ['-B', '/opt/mybot/search.py'], {
    cwd: '/tmp',
    env: { HOME: '/tmp', PATH: process.env.PATH, TMPDIR: '/tmp', LANG: 'C.UTF-8', PYTHONPATH: '/opt/search/site-packages' },
    stdio: ['pipe', 'pipe', 'ignore'],
    signal: AbortSignal.any([signal, AbortSignal.timeout(120_000)]),
  });
  const chunks = [];
  let size = 0;
  let failed = false;
  const fail = () => { failed = true; };
  child.on('error', fail);
  child.stdin.on('error', fail);
  child.stdout.on('data', chunk => {
    size += chunk.length;
    if (size <= limit) chunks.push(chunk);
    else child.kill();
  });
  const exited = new Promise(resolve => child.once('close', resolve));
  child.stdin.end(JSON.stringify(input));
  const code = await exited;
  if (failed || code !== 0 || size > limit) throw failure('search_failed', searchFailed);
  try {
    const results = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if (Array.isArray(results)) return results;
  } catch {
  }
  throw failure('search_failed', searchFailed);
}

async function search(query, signal) {
  const response = await request({ command: 'search-config', args: {}, timeoutMs: 10_000 }, { signal })
    .catch(error => { throw failure(error.code ?? 'UNAVAILABLE', 'Could not read search settings.'); });
  if (!response.ok) {
    const { code } = response.error;
    const message = code === 'search_not_configured'
      ? 'Select a default search engine in Web search settings.'
      : 'Could not read search settings.';
    throw failure(code, message);
  }
  const { engine, apiKey } = response.result ?? {};
  if (typeof engine !== 'string' || !engine || (apiKey !== undefined && typeof apiKey !== 'string')) {
    throw failure('INVALID_RESPONSE', 'Could not read search settings.');
  }
  const configuration = { engines: [engine], apiKeys: apiKey === undefined ? {} : { [engine]: apiKey } };
  return runWorker({ operation: 'search', query, configuration }, signal);
}

async function main() {
  const controller = new AbortController();
  const cancel = () => controller.abort();
  process.once('SIGINT', cancel);
  process.once('SIGTERM', cancel);
  try {
    const parsed = parseArgs(process.argv.slice(2));
    if (parsed.help) { process.stdout.write(help); return; }
    const result = await search(parsed.query, controller.signal);
    process.stdout.write(JSON.stringify({ ok: true, result }) + '\n');
  } catch (error) {
    const [code, message] = controller.signal.aborted
      ? ['CANCELLED', 'Web search cancelled.']
      : [error.code ?? 'search_failed', error.code ? error.message : searchFailed];
    process.stdout.write(JSON.stringify({ ok: false, error: { code, message } }) + '\n');
    process.exitCode = code === 'INVALID_ARGUMENT' ? 2 : 1;
  } finally {
    process.removeListener('SIGINT', cancel);
    process.removeListener('SIGTERM', cancel);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
