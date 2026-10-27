import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const worker = fileURLToPath(new URL('../../scripts/runtime/environment/search.py', import.meta.url));
const fixture = String.raw`
import importlib.util, json, os, sys, tempfile, types
spec = importlib.util.spec_from_file_location("search_worker", sys.argv[1])
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)
payload = json.loads(sys.argv[2])
directories = []
class Response:
    status_code = payload.get("status", 200)
    def get_json(self):
        return payload["body"]
class Client:
    def __enter__(self): return self
    def __exit__(self, *args): pass
    def get(self, path, query_string):
        assert path == "/search"
        assert query_string["format"] == "json"
        with open(os.environ["SEARXNG_SETTINGS_PATH"], encoding="utf-8") as stream:
            settings = json.load(stream)
        assert settings["use_default_settings"]["engines"]["keep_only"] == ["braveapi"]
        assert settings["engines"] == [{"name":"braveapi", "engine":"braveapi", "shortcut":"braveapi", "disabled":False, "inactive":False, "api_key":"private-key"}]
        assert settings["server"]["limiter"] is False
        assert settings["search"]["formats"] == ["json"]
        assert tempfile.gettempdir() == os.path.dirname(os.environ["SEARXNG_SETTINGS_PATH"])
        directories.append(tempfile.gettempdir())
        return Response()
webapp = types.ModuleType("searx.webapp")
webapp.app = types.SimpleNamespace(test_client=lambda: Client())
sys.modules["searx"] = types.ModuleType("searx")
sys.modules["searx.webapp"] = webapp
worker.main()
assert directories and all(not os.path.exists(path) for path in directories)
`;

function run(body, request = { query: 'A search', engines: ['braveapi'], apiKeys: { braveapi: 'private-key' } }) {
  return spawnSync('python', ['-c', fixture, worker, JSON.stringify({ body })], {
    input: JSON.stringify(request), encoding: 'utf8',
  });
}

test('search worker configures selected engines and returns bounded plain-text results', () => {
  const response = run({ results: Array.from({ length: 8 }, () => ({
    title: 'A source', url: 'https://example.com', content: '<b>A &amp; B</b> ' + '\u{1f600}'.repeat(1000),
  })) });
  assert.equal(response.status, 0, response.stderr);
  const results = JSON.parse(response.stdout);
  assert.equal(results.length, 5);
  assert.equal(results[0].summary.startsWith('A & B '), true);
  assert.equal([...results[0].summary].length, 800);
  assert.equal(response.stdout.includes('private-key'), false);
});

test('search worker distinguishes no results from failed engines and conceals errors', () => {
  const empty = run({ results: [] });
  assert.equal(empty.status, 0, empty.stderr);
  assert.deepEqual(JSON.parse(empty.stdout), []);
  for (const body of [{ results: [], unresponsive_engines: [['braveapi', 'private-key']] }, {}, { results: [{ content: 'private-key' }] }]) {
    const failed = run(body);
    assert.equal(failed.status, 1);
    assert.equal(failed.stdout, '');
    assert.equal(failed.stderr.includes('private-key'), false);
    assert.match(failed.stderr, /Web search failed/);
  }
});

test('search worker rejects invalid queries, engines and missing keys', () => {
  for (const request of [
    { query: '', engines: ['braveapi'], apiKeys: {} },
    { query: 'A search', engines: ['unknown'], apiKeys: {} },
    { query: 'A search', engines: ['braveapi'], apiKeys: {} },
  ]) {
    const failed = run({ results: [] }, request);
    assert.equal(failed.status, 1);
    assert.equal(failed.stdout, '');
    assert.match(failed.stderr, /Web search failed/);
  }
});
