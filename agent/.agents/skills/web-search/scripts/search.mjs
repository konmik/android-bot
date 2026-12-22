#!/usr/bin/env node
import { pathToFileURL } from 'node:url';
import { request } from '../../device-control/scripts/control.mjs';
import { maxResults, providers } from './providers.mjs';

const help = 'Usage: search.mjs "query" (1-128 characters). Output is JSON. Configure search engines in app settings.\n';
const searchFailedMessage = 'Web search failed. Check search settings and the network.';
const configureSearch = 'Select a supported search engine in Web search settings and enter an API key if required.';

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

async function readProviderJson(response) {
  if (!response.ok) {
    await response.body?.cancel();
    throw new Error(searchFailedMessage);
  }
  const chunks = [];
  let size = 0;
  for await (const chunk of response.body) {
    size += chunk.byteLength;
    if (size > 1024 * 1024) throw new Error(searchFailedMessage);
    chunks.push(chunk);
  }
  const payload = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) throw new Error(searchFailedMessage);
  return payload;
}

const htmlEntities = { amp: '&', apos: "'", gt: '>', lt: '<', nbsp: ' ', quot: '"' };

function sanitizeResultText(value, keyForms) {
  let text = value.replace(/<\/?[a-z][^<>]*>/gi, '').replace(/&(#(?:x[\da-f]+|\d+)|[a-z]+);/gi, (entity, name) => {
    if (Object.hasOwn(htmlEntities, name)) return htmlEntities[name];
    if (!name.startsWith('#')) return entity;
    const hex = name[1].toLowerCase() === 'x';
    const code = Number.parseInt(name.slice(hex ? 2 : 1), hex ? 16 : 10);
    return code > 0 && code <= 0x10ffff && !(code >= 0xd800 && code <= 0xdfff) ? String.fromCodePoint(code) : '\ufffd';
  });
  for (const key of keyForms) text = text.replaceAll(key, '[redacted]');
  return text;
}

async function searchProvider(provider, query, apiKey, signal) {
  try {
    const [url, options] = provider.buildRequest(query, apiKey);
    const response = await fetch(url, { ...options, redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(20_000)]) });
    const items = provider.selectResults(await readProviderJson(response));
    const results = [];
    const keyForms = apiKey
      ? [...new Set([apiKey, encodeURIComponent(apiKey), new URLSearchParams({ key: apiKey }).toString().slice('key='.length)])]
      : [];
    for (const item of items) {
      if (typeof item?.title !== 'string' || typeof item.url !== 'string' || !/^https?:\/\//i.test(item.url) || !URL.canParse(item.url)) continue;
      if (keyForms.some(key => item.url.includes(key))) continue;
      results.push({
        title: sanitizeResultText(item.title, keyForms),
        url: item.url,
        summary: typeof item.summary === 'string' ? [...sanitizeResultText(item.summary, keyForms)].slice(0, 800).join('') : '',
      });
      if (results.length === maxResults) break;
    }
    if (Buffer.byteLength(JSON.stringify(results)) > 65_536) throw new Error(searchFailedMessage);
    return results;
  } catch {
    throw failure('search_failed', searchFailedMessage);
  }
}

async function searchConfiguredProvider(query, signal) {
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
  if (!Object.hasOwn(providers, engine)) throw failure('search_not_configured', configureSearch);
  const provider = providers[engine];
  const key = apiKey?.trim() || undefined;
  if (provider.requiresKey && !key) throw failure('search_not_configured', configureSearch);
  return searchProvider(provider, query, key, signal);
}

async function main() {
  const controller = new AbortController();
  const cancel = () => controller.abort();
  process.once('SIGINT', cancel);
  process.once('SIGTERM', cancel);
  try {
    const parsed = parseArgs(process.argv.slice(2));
    if (parsed.help) { process.stdout.write(help); return; }
    const result = await searchConfiguredProvider(parsed.query, controller.signal);
    process.stdout.write(JSON.stringify({ ok: true, result }) + '\n');
  } catch (error) {
    const [code, message] = controller.signal.aborted
      ? ['CANCELLED', 'Web search cancelled.']
      : [error.code ?? 'search_failed', error.code ? error.message : searchFailedMessage];
    process.stdout.write(JSON.stringify({ ok: false, error: { code, message } }) + '\n');
    process.exitCode = code === 'INVALID_ARGUMENT' ? 2 : 1;
  } finally {
    process.removeListener('SIGINT', cancel);
    process.removeListener('SIGTERM', cancel);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
