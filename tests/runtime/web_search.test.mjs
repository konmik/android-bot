import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import catalogue from '../../agent/.agents/skills/web-search/providers.json' with { type: 'json' };
import { providers } from '../../agent/.agents/skills/web-search/scripts/providers.mjs';
import { parseArgs } from '../../agent/.agents/skills/web-search/scripts/search.mjs';

const cli = fileURLToPath(new URL('../../agent/.agents/skills/web-search/scripts/search.mjs', import.meta.url));
const preload = `
import assert from 'node:assert/strict';
globalThis.fetch = async (input, options) => {
  const url = new URL(input);
  const headers = new Headers(options.headers);
  assert.equal(url.protocol, 'https:');
  assert.equal(options.redirect, 'error');
  assert.equal(options.signal.aborted, false);
  if (url.hostname === 'api.keenable.ai') {
    assert.deepEqual(JSON.parse(options.body), { query: process.argv[2], max_results: 5, disable_cards: true });
    if (url.pathname === '/v1/search/public') {
      assert.equal(headers.get('X-Keenable-Title'), process.env.APP_NAME);
      assert.equal(headers.has('X-API-Key'), false);
    } else {
      assert.equal(url.pathname, '/v1/search');
      assert.equal(headers.get('X-API-Key'), 'keenable-key');
    }
    return Response.json({ results: [{ title: 'Keenable', url: 'https://example.com', snippet: 'Summary' }] });
  }
  if (url.hostname === 'api.mojeek.com') {
    assert.equal(url.searchParams.get('api_key'), 'fixture + key');
    return Response.json({ response: { status: 'OK', results: [
      { title: 'Reflected key URL', url: 'https://example.com/?key=fixture+%2B+key' },
      { title: 'Mojeek', url: 'https://example.com/', desc: 'A fixture+%2B+key and fixture%20%2B%20key B' },
    ] } });
  }
  if (url.hostname === 'api.linkup.so') {
    assert.equal(url.href, 'https://api.linkup.so/v1/search');
    assert.equal(options.method, 'POST');
    assert.equal(headers.get('Authorization'), 'Bearer linkup-key');
    assert.equal(headers.get('Content-Type'), 'application/json');
    assert.deepEqual(JSON.parse(options.body), {
      q: process.argv[2], depth: 'fast', outputType: 'searchResults', maxResults: 5,
    });
    return Response.json({ results: [{ type: 'text', name: 'Linkup', url: 'https://example.com/', content: 'Summary' }] });
  }
  if (url.hostname === 'api.tavily.com') {
    assert.equal(url.href, 'https://api.tavily.com/search');
    assert.equal(options.method, 'POST');
    assert.equal(headers.get('Authorization'), 'Bearer tavily-key');
    assert.equal(headers.get('Content-Type'), 'application/json');
    const body = JSON.parse(options.body);
    assert.deepEqual(body, { query: process.argv[2], max_results: 5 });
    const longSummary = 'A &amp; B ' + '\\u{1f600}'.repeat(900);
    return Response.json({ results: Array.from({ length: 7 }, (_, index) => ({
      title: 'Tavily ' + index, url: 'https://example.com/' + index, content: longSummary,
    })) });
  }
  assert.equal(url.origin + url.pathname, 'https://api.search.brave.com/res/v1/web/search');
  assert.equal(options.method ?? 'GET', 'GET');
  assert.equal(options.body, undefined);
  assert.equal(headers.get('X-Subscription-Token'), 'brave-key');
  assert.deepEqual(Object.fromEntries(url.searchParams), {
    q: process.argv[2], count: '5', result_filter: 'web', text_decorations: 'false',
  });
  switch (process.argv[2]) {
    case 'fail': throw new Error('brave-key');
    case 'http error': return Response.json({ error: 'brave-key' }, { status: 401 });
    case 'invalid json': return new Response('brave-key');
    case 'invalid array': return Response.json([]);
    case 'oversized': return new Response('x'.repeat(1024 * 1024 + 1));
    case 'no results': return Response.json({ type: 'search', web: null });
    case 'cancel':
      queueMicrotask(() => process.emit('SIGTERM'));
      return new Promise((resolve, reject) => {
        options.signal.addEventListener('abort', () => reject(options.signal.reason), { once: true });
      });
  }
  return Response.json({ web: { results: [
    { title: 'Ignored', url: 'javascript:alert(1)', description: 'Invalid URL' },
    { title: 'Ignored', url: 'https://example.com/brave-key', description: 'Reflected key' },
    { title: '<b>Brave</b> brave-key', url: 'https://example.com', description: '<b>A</b> &amp; B &#x1f600; brave-key' },
  ] } });
};
`;

async function run(args, socketPath = '') {
  const child = spawn(process.execPath, ['--import', `data:text/javascript;base64,${Buffer.from(preload).toString('base64')}`, cli, ...args], {
    env: { ...process.env, APP_NAME: 'Test Search App', PHONE_SOCKET: socketPath, PHONE_OWNER: 'search-conversation' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let stdout = '';
  let stderr = '';
  child.stdout.on('data', chunk => { stdout += chunk; });
  child.stderr.on('data', chunk => { stderr += chunk; });
  const [code] = await once(child, 'close');
  return { code, stdout, stderr };
}

test('search CLI fetches current settings and calls the selected provider API', async t => {
  const socketPath = process.platform === 'win32' ? `\\\\.\\pipe\\com.zoffl.android.bot-search-${randomUUID()}` : path.join(os.tmpdir(), `search-${randomUUID()}.sock`);
  const received = [];
  let settings = { engine: 'braveapi', apiKey: 'brave-key' };
  const server = net.createServer(socket => {
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      if (!input.includes('\n')) return;
      const payload = JSON.parse(input.split('\n')[0]);
      received.push(payload);
      socket.end(JSON.stringify(settings
        ? { id: payload.id, ok: true, result: settings }
        : { id: payload.id, ok: false, error: { code: 'search_not_configured', message: 'Select a default search engine.' } }) + '\n');
    });
  });
  server.listen(socketPath);
  await once(server, 'listening');
  t.after(() => new Promise(resolve => server.close(resolve)));
  const query = '"quoted" \u65e5\u672c\u8a9e \u{1f600} $(echo injected)';
  const response = await run([query], socketPath);
  assert.equal(response.code, 0, response.stdout);
  assert.equal(response.stderr, '');
  assert.deepEqual(JSON.parse(response.stdout), {
    ok: true, result: [{ title: 'Brave [redacted]', url: 'https://example.com', summary: 'A & B \u{1f600} [redacted]' }],
  });
  for (const query of ['fail', 'http error', 'invalid json', 'invalid array', 'oversized']) {
    const failed = await run([query], socketPath);
    assert.equal(failed.code, 1);
    assert.equal(JSON.parse(failed.stdout).error.code, 'search_failed');
    assert.equal(failed.stdout.includes('brave-key'), false);
    assert.equal(failed.stderr, '');
  }
  const empty = await run(['no results'], socketPath);
  assert.equal(empty.code, 0, empty.stdout);
  assert.deepEqual(JSON.parse(empty.stdout), { ok: true, result: [] });
  const cancelled = await run(['cancel'], socketPath);
  assert.equal(cancelled.code, 1);
  assert.equal(JSON.parse(cancelled.stdout).error.code, 'CANCELLED');
  settings = { engine: 'tavily', apiKey: 'tavily-key' };
  const afterChange = await run([query], socketPath);
  assert.equal(afterChange.code, 0, afterChange.stdout);
  const { result } = JSON.parse(afterChange.stdout);
  assert.equal(result.length, 5);
  assert.deepEqual(result[0], { title: 'Tavily 0', url: 'https://example.com/0', summary: 'A & B ' + '\u{1f600}'.repeat(794) });
  for (const selection of [{ engine: 'keenable' }, { engine: 'keenable', apiKey: 'keenable-key' }]) {
    settings = selection;
    const response = await run([query], socketPath);
    assert.equal(response.code, 0, response.stdout);
    assert.deepEqual(JSON.parse(response.stdout), {
      ok: true, result: [{ title: 'Keenable', url: 'https://example.com', summary: 'Summary' }],
    });
  }
  settings = { engine: 'mojeek', apiKey: 'fixture + key' };
  const mojeek = await run([query], socketPath);
  assert.equal(mojeek.code, 0, mojeek.stdout);
  assert.deepEqual(JSON.parse(mojeek.stdout), {
    ok: true, result: [{ title: 'Mojeek', url: 'https://example.com/', summary: 'A [redacted] and [redacted] B' }],
  });
  settings = { engine: 'linkup', apiKey: 'linkup-key' };
  const linkup = await run([query], socketPath);
  assert.equal(linkup.code, 0, linkup.stdout);
  assert.deepEqual(JSON.parse(linkup.stdout), {
    ok: true, result: [{ title: 'Linkup', url: 'https://example.com/', summary: 'Summary' }],
  });
  for (const unconfigured of [null, { engine: 'tavily' }, { engine: 'linkup' }, { engine: 'unknown', apiKey: 'private-key' }]) {
    settings = unconfigured;
    const failed = await run([query], socketPath);
    assert.equal(failed.code, 1);
    assert.equal(JSON.parse(failed.stdout).error.code, 'search_not_configured');
  }
  assert.equal(received.length, 17);
  for (const { id, ...request } of received) {
    assert.deepEqual(request, { command: 'search-config', owner: 'search-conversation', args: {}, timeoutMs: 10_000 });
  }
});

test('every configured search engine has its own direct provider', () => {
  assert.deepEqual([...catalogue].sort(), Object.keys(providers).sort());
  for (const engine of catalogue) {
    const [url] = providers[engine].buildRequest('test + query', 'test-key');
    assert.equal(url.protocol, 'https:', engine);
  }
});

test('restored APIs send the query and key in the provider format', () => {
  const query = 'test + query';
  const key = 'fixture + key';
  const cases = [
    ['deepseek', 'https://api.deepseek.com/v1/tools/search', 'Authorization', 'Bearer ' + key, { query, count: 5 }],
    ['exaapi', 'https://api.exa.ai/search', 'X-API-Key', key, { query, numResults: 5, contents: { text: { maxCharacters: 800 } } }],
    ['jina', 'https://s.jina.ai/search', 'Authorization', 'Bearer ' + key, { q: query, num: 5 }],
  ];
  for (const [engine, endpoint, header, value, body] of cases) {
    const [url, options] = providers[engine].buildRequest(query, key);
    assert.equal(url.href, endpoint, engine);
    assert.equal(options.method, 'POST', engine);
    assert.equal(new Headers(options.headers).get(header), value, engine);
    assert.deepEqual(JSON.parse(options.body), body, engine);
  }
  const [url, options] = providers.mojeek.buildRequest(query, key);
  assert.equal(url.origin + url.pathname, 'https://api.mojeek.com/search');
  assert.equal(options.method ?? 'GET', 'GET');
  assert.deepEqual(Object.fromEntries(url.searchParams), { q: query, t: '5', fmt: 'json', api_key: key });
});

test('restored APIs normalize their results', () => {
  const url = 'https://example.com/';
  const example = { title: 'Example', url, summary: 'Summary' };
  const cases = [
    ['deepseek', { results: [example] }, example],
    ['exaapi', { results: [{ title: 'Example', url, text: 'Summary' }] }, example],
    ['jina', { data: [{ title: 'Example', url, description: 'Summary' }] }, example],
    ['keenable', { results: [{ title: 'Example', url, snippet: 'Summary' }] }, example],
    ['mojeek', { response: { status: 'OK', results: [{ title: 'Example', url, desc: 'Summary' }] } }, example],
  ];
  for (const [engine, payload, expected] of cases) {
    assert.deepEqual(providers[engine].selectResults(payload), [expected], engine);
  }
});

test('search CLI validates arguments before attempting a connection', async () => {
  for (const args of [[], ['one', 'two']]) {
    assert.throws(() => parseArgs(args), { code: 'INVALID_ARGUMENT' });
  }
  for (const query of ['', '   ', '\u001f', '\u{1f600}'.repeat(129)]) {
    assert.throws(() => parseArgs([query]), { code: 'invalid_arguments' });
  }
  const maximum = '\u{1f600}'.repeat(128);
  assert.deepEqual(parseArgs([maximum]), { query: maximum });
  const invalid = await run([]);
  assert.equal(invalid.code, 2);
  assert.equal(JSON.parse(invalid.stdout).error.code, 'INVALID_ARGUMENT');
  const invalidQuery = await run([' ']);
  assert.equal(invalidQuery.code, 1);
  assert.equal(JSON.parse(invalidQuery.stdout).error.code, 'invalid_arguments');
  const missingApp = await run(['query']);
  assert.equal(missingApp.code, 1);
  assert.equal(JSON.parse(missingApp.stdout).error.code, 'UNAVAILABLE');
  const help = await run(['--help']);
  assert.equal(help.code, 0);
  assert.match(help.stdout, /search\.mjs/);
});
