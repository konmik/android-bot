import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const worker = fileURLToPath(new URL('../../scripts/runtime/environment/search.py', import.meta.url));
const fixture = String.raw`
import importlib.abc, importlib.util, io, json, os, sys, tempfile, types
spec = importlib.util.spec_from_file_location("search_worker", sys.argv[1])
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)
payload = json.load(sys.stdin)
sys.stdin = io.StringIO(json.dumps(payload.pop("request")))
directories = []
def ready():
    directory = tempfile.gettempdir()
    assert directory == os.environ["TMPDIR"] == os.environ["XDG_CACHE_HOME"]
    directories.append(directory)
definitions = [{"name":"new paid engine", "display_name":"Paid Search", "engine":"different_module", "shortcut":"original", "categories":["general"], "inactive":True},
               {"name":"new free engine", "display_name":"Free Search", "engine":"free_module", "categories":["general"]},
               {"name":"optional key engine", "display_name":"Optional Search", "engine":"optional_module", "categories":["general"], "disabled":True},
               {"name":"needs other credentials", "engine":"other_module", "categories":["general"]},
               {"name":"image engine", "engine":"images_module", "categories":["images"]}]
searx = types.ModuleType("searx")
searx.__path__ = []
searx.settings = {"engines":definitions}
sys.modules["searx"] = searx
engines = types.ModuleType("searx.engines")
engines.ENGINE_DIR = "native-engine-directory"
def update(engine, definition):
    ready()
    engine.name = definition["name"]
    if "display_name" in definition: engine.display_name = definition["display_name"]
    engine.categories = definition["categories"]
    engine.engine_type = "online"
    engine.disabled = definition.get("disabled", False)
    engine.inactive = definition.get("inactive", False)
engines.update_engine_attributes = update
sys.modules["searx.engines"] = engines
utils = types.ModuleType("searx.utils")
def load(filename, directory):
    assert directory == "native-engine-directory"
    module = types.SimpleNamespace(about=types.SimpleNamespace(require_api_key=filename in ["different_module.py", "other_module.py"]))
    if filename in ["different_module.py", "optional_module.py"]: module.api_key = ""
    return module
utils.load_module = load
sys.modules["searx.utils"] = utils
class Client:
    def __enter__(self): return self
    def __exit__(self, *args): pass
    def get(self, path, query_string):
        assert not os.path.exists(os.environ["SEARXNG_SETTINGS_PATH"])
        assert path == "/search"
        assert query_string == {"q":"A search", "format":"json"}
        return types.SimpleNamespace(status_code=payload.get("status", 200), get_json=lambda: payload["body"])
class AppLoader(importlib.abc.MetaPathFinder, importlib.abc.Loader):
    def find_spec(self, fullname, path=None, target=None):
        if fullname == "searx.webapp": return importlib.util.spec_from_loader(fullname, self)
    def create_module(self, spec): return None
    def exec_module(self, module):
        ready()
        path = os.environ["SEARXNG_SETTINGS_PATH"]
        if os.name == "posix":
            assert os.stat(path).st_mode & 0o777 == 0o600
        print("private-key", file=sys.stderr)
        with open(path, encoding="utf-8") as stream:
            settings = json.load(stream)
        if payload.get("defaults"):
            assert settings["use_default_settings"] is True
            assert "engines" not in settings
        else:
            assert settings["use_default_settings"]["engines"]["keep_only"] == ["new paid engine"]
            assert settings["engines"] == [{"name":"new paid engine", "disabled":False, "inactive":False, "api_key":"private-key"}]
            resolved = {**definitions[0], **settings["engines"][0]}
            assert resolved["engine"] == "different_module" and resolved["shortcut"] == "original"
        assert settings["server"]["limiter"] is False
        assert settings["search"]["formats"] == ["json"]
        module.app = types.SimpleNamespace(test_client=lambda: Client())
sys.meta_path.insert(0, AppLoader())
worker.main()
assert directories and all(not os.path.exists(path) for path in directories)
`;

function run(body, request = { operation: 'search', query: 'A search', configuration: { engines: ['new paid engine'], apiKeys: { 'new paid engine': 'private-key' } } }, options = {}) {
  return spawnSync('python', ['-c', fixture, worker], {
    input: JSON.stringify({ body, request, ...options }), encoding: 'utf8',
  });
}

test('catalogue metadata and defaults come from native engines without a curated list', () => {
  const response = run({}, { operation: 'catalogue' });
  assert.equal(response.status, 0, response.stderr);
  assert.deepEqual(JSON.parse(response.stdout), [
    { id: 'new paid engine', displayName: 'Paid Search', enabledByDefault: false, hasApiKey: true, requiresKey: true },
    { id: 'new free engine', displayName: 'Free Search', enabledByDefault: true, hasApiKey: false, requiresKey: false },
    { id: 'optional key engine', displayName: 'Optional Search', enabledByDefault: false, hasApiKey: true, requiresKey: false },
  ]);
});

test('search preserves native engine aliases and options and bounds plain-text results', () => {
  const response = run({ results: Array.from({ length: 8 }, () => ({
    title: 'A source', url: 'https://example.com', content: '<b>A &amp; B</b> ' + '\u{1f600}'.repeat(1000),
  })) });
  assert.equal(response.status, 0, response.stderr);
  assert.equal(response.stderr, '');
  const results = JSON.parse(response.stdout);
  assert.equal(results.length, 5);
  assert.equal(results[0].summary.startsWith('A & B '), true);
  assert.equal([...results[0].summary].length, 800);
  assert.equal(response.stdout.includes('private-key'), false);
});

test('unset selection leaves native defaults intact', () => {
  const response = run({ results: [] }, { operation: 'search', query: 'A search', configuration: { engines: null, apiKeys: {} } }, { defaults: true });
  assert.equal(response.status, 0, response.stderr);
  assert.deepEqual(JSON.parse(response.stdout), []);
});

test('search distinguishes no results from failed engines and conceals invalid responses', () => {
  const empty = run({ results: [] });
  assert.equal(empty.status, 0, empty.stderr);
  assert.deepEqual(JSON.parse(empty.stdout), []);
  for (const body of [{ results: [], unresponsive_engines: [['new paid engine', 'private-key']] }, {}, { results: [{ content: 'private-key' }] },
    { results: Array.from({ length: 5 }, () => ({ title: 'x'.repeat(14000), url: 'https://example.com', content: '' })) }]) {
    const failed = run(body);
    assert.equal(failed.status, 1);
    assert.equal(failed.stdout, '');
    assert.equal(failed.stderr.includes('private-key'), false);
    assert.match(failed.stderr, /Web search failed/);
  }
});
