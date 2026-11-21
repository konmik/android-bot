import contextlib
import html
import json
import os
import re
import secrets
import signal
import sys
import tempfile


def catalogue():
    from searx import settings
    from searx.engines import ENGINE_DIR, update_engine_attributes
    from searx.utils import load_module

    result = []
    for definition in settings["engines"]:
        engine = load_module(definition["engine"] + ".py", ENGINE_DIR)
        update_engine_attributes(engine, definition)
        has_key = hasattr(engine, "api_key")
        requires_key = bool(engine.about.require_api_key)
        if engine.engine_type == "online" and "general" in engine.categories and (not requires_key or has_key):
            result.append({"id": engine.name, "displayName": engine.display_name, "enabledByDefault": not engine.disabled and not engine.inactive,
                           "hasApiKey": has_key, "requiresKey": requires_key})
    return result


def search(request, directory):
    saved = request["configuration"]
    selected = saved["engines"]
    configuration = {
        "use_default_settings": True if selected is None else {"engines": {"keep_only": selected}},
        "general": {"debug": False, "enable_metrics": False},
        "server": {"secret_key": secrets.token_hex(32), "limiter": False, "image_proxy": False},
        "search": {"formats": ["json"]},
        "outgoing": {"request_timeout": 15.0, "max_request_timeout": 20.0},
        "valkey": {"url": False},
    }
    if selected is not None:
        configuration["engines"] = [
            {"name": name, "disabled": False, "inactive": False,
             **({"api_key": saved["apiKeys"][name]} if name in saved["apiKeys"] else {})}
            for name in selected
        ]
    with tempfile.NamedTemporaryFile(mode="w", dir=directory, suffix=".yml", encoding="utf-8", delete_on_close=False) as output:
        json.dump(configuration, output)
        output.flush()
        os.environ["SEARXNG_SETTINGS_PATH"] = output.name
        from searx.webapp import app

    with app.test_client() as client:
        response = client.get("/search", query_string={"q": request["query"], "format": "json"})
    if response.status_code != 200:
        raise RuntimeError("Search failed")
    payload = response.get_json()
    if not payload["results"] and payload.get("unresponsive_engines"):
        raise RuntimeError("Search engines unavailable")
    return [
        {"title": item["title"], "url": item["url"],
         "summary": html.unescape(re.sub(r"<[^>]*>", "", item.get("content", "")))[:800]}
        for item in payload["results"][:5]
    ]


def main():
    try:
        request = json.load(sys.stdin)
        with tempfile.TemporaryDirectory(prefix="mybot-search-") as directory, open(os.devnull, "w") as quiet:
            with contextlib.redirect_stdout(quiet), contextlib.redirect_stderr(quiet):
                os.environ["XDG_CACHE_HOME"] = os.environ["TMPDIR"] = directory
                tempfile.tempdir = directory
                if request["operation"] == "catalogue":
                    result = catalogue()
                elif request["operation"] == "search":
                    result = search(request, directory)
                else:
                    raise ValueError("Unknown search operation")
        encoded = json.dumps(result, ensure_ascii=True)
        if len(encoded) > 65536:
            raise ValueError("Search output is too large")
        sys.stdout.write(encoded + "\n")
    except Exception:
        sys.stderr.write("Web search failed. Check search settings and the network.\n")
        sys.exit(1)


def terminate(_signal, _frame):
    raise SystemExit(1)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    main()
