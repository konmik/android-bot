import contextlib
import html
import json
import os
import re
import secrets
import sys
import tempfile


def search(request):
    query = request["query"]
    if not isinstance(query, str) or not query.strip() or len(query) > 128:
        raise ValueError("Invalid query")
    supported = {"duckduckgo", "brave", "braveapi", "kagi"}
    selected = request["engines"]
    keys = request["apiKeys"]
    if not selected or not isinstance(selected, list) or not set(selected) <= supported:
        raise ValueError("Invalid engines")
    engines = []
    for name in selected:
        engine = {"name": name, "engine": name, "shortcut": name, "disabled": False, "inactive": False}
        if name in {"braveapi", "kagi"}:
            if not isinstance(keys.get(name), str) or not keys[name].strip():
                raise ValueError("Missing API key")
            engine["api_key"] = keys[name]
        engines.append(engine)
    with tempfile.TemporaryDirectory(prefix="mybot-search-") as directory:
        configuration = {
            "use_default_settings": {"engines": {"keep_only": selected}},
            "general": {"debug": False, "enable_metrics": False},
            "server": {"secret_key": secrets.token_hex(32), "limiter": False, "image_proxy": False},
            "search": {"formats": ["json"]},
            "outgoing": {"request_timeout": 15.0, "max_request_timeout": 20.0},
            "engines": engines,
            "valkey": {"url": False},
        }
        settings = os.path.join(directory, "settings.yml")
        with open(settings, "w", encoding="utf-8") as output:
            json.dump(configuration, output)
        os.environ["SEARXNG_SETTINGS_PATH"] = settings
        os.environ["XDG_CACHE_HOME"] = directory
        os.environ["TMPDIR"] = directory
        tempfile.tempdir = directory
        from searx.webapp import app

        with app.test_client() as client:
            response = client.get("/search", query_string={"q": query, "format": "json", "engines": ",".join(selected)})
        if response.status_code != 200:
            raise RuntimeError("Search failed")
        payload = response.get_json()
        if not payload["results"] and payload.get("unresponsive_engines"):
            raise RuntimeError("Search engines unavailable")
        return [
            {
                "title": item["title"],
                "url": item["url"],
                "summary": html.unescape(re.sub(r"<[^>]*>", "", item.get("content", "")))[:800],
            }
            for item in payload["results"][:5]
        ]


def main():
    try:
        request = json.load(sys.stdin)
        with contextlib.redirect_stdout(sys.stderr):
            results = search(request)
        json.dump(results, sys.stdout, ensure_ascii=True)
        sys.stdout.write("\n")
    except Exception:
        sys.stderr.write("Web search failed. Check search settings and the network.\n")
        sys.exit(1)


if __name__ == "__main__":
    main()
