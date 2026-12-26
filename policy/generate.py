import argparse
import html
import json
from pathlib import Path
import re

ROOT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_SOURCE = ROOT_DIR / "androidApp" / "src" / "main" / "assets" / "data_policy.json"
DEFAULT_OUTPUT = Path(__file__).resolve().parent / "privacy-policy.html"
SETTINGS_FILE = ROOT_DIR / "settings.gradle.kts"
APP_GRADLE_FILE = ROOT_DIR / "androidApp" / "build.gradle.kts"

BADGE_CLASSES = {
    "local": "badge-local",
    "external": "badge-external",
    "security": "badge-security",
    "contact": "badge-security",
}

STYLE = """    :root {
      color-scheme: light dark;
      --bg: #f6f7f9;
      --surface: #ffffff;
      --summary-bg: #e8f0fe;
      --summary-fg: #174ea6;
      --text: #1b1f23;
      --muted: #4b5563;
      --border: #e5e7eb;
      --link: #1a56db;
      --badge-local-bg: #e6f4ea;
      --badge-local-fg: #137333;
      --badge-external-bg: #e8f0fe;
      --badge-external-fg: #174ea6;
      --badge-security-bg: #f1f3f4;
      --badge-security-fg: #3c4043;
    }

    @media (prefers-color-scheme: dark) {
      :root {
        --bg: #111318;
        --surface: #1b1f27;
        --summary-bg: #1d2d4a;
        --summary-fg: #d2e3fc;
        --text: #e8eaed;
        --muted: #b0b7c3;
        --border: #2c323d;
        --link: #8ab4f8;
        --badge-local-bg: #183625;
        --badge-local-fg: #81c995;
        --badge-external-bg: #1d2d4a;
        --badge-external-fg: #aecbfa;
        --badge-security-bg: #2a2f3a;
        --badge-security-fg: #c4c9d4;
      }
    }

    * {
      box-sizing: border-box;
    }

    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
      line-height: 1.6;
      background: var(--bg);
      color: var(--text);
    }

    main {
      max-width: 760px;
      margin: 0 auto;
      padding: 32px 20px 48px;
    }

    header {
      margin-bottom: 24px;
    }

    h1 {
      margin: 0 0 8px;
      font-size: 1.85rem;
      line-height: 1.25;
    }

    .meta {
      margin: 0;
      color: var(--muted);
      font-size: 0.95rem;
    }

    .summary {
      background: var(--summary-bg);
      color: var(--summary-fg);
      border-radius: 16px;
      padding: 20px;
      margin-bottom: 20px;
    }

    .summary h2 {
      margin: 0 0 10px;
      font-size: 1rem;
      text-transform: uppercase;
      letter-spacing: 0.04em;
    }

    .summary p {
      margin: 0 0 10px;
    }

    .summary p:last-child {
      margin-bottom: 0;
    }

    section.card {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 16px;
      padding: 20px;
      margin-bottom: 16px;
    }

    .section-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 12px;
    }

    .section-header h2 {
      margin: 0;
      font-size: 1.15rem;
      line-height: 1.3;
    }

    .badge {
      flex-shrink: 0;
      font-size: 0.78rem;
      font-weight: 600;
      padding: 4px 10px;
      border-radius: 999px;
    }

    .badge-local {
      background: var(--badge-local-bg);
      color: var(--badge-local-fg);
    }

    .badge-external {
      background: var(--badge-external-bg);
      color: var(--badge-external-fg);
    }

    .badge-security {
      background: var(--badge-security-bg);
      color: var(--badge-security-fg);
    }

    ul {
      margin: 0;
      padding-left: 20px;
    }

    li {
      margin-bottom: 10px;
      color: var(--muted);
    }

    li:last-child {
      margin-bottom: 0;
    }

    li strong {
      color: var(--text);
      font-weight: 600;
    }

    a {
      color: var(--link);
    }

    footer {
      margin-top: 24px;
      color: var(--muted);
      font-size: 0.9rem;
    }"""


def read_match(path: Path, pattern: str) -> str:
    match = re.search(pattern, path.read_text(encoding="utf-8"))
    if not match:
        raise ValueError(f"Could not find {pattern} in {path}")
    return match.group(1)


def format_text(text: str, app_name: str, package_name: str) -> str:
    expanded = (
        text.replace("{{APP_NAME}}", app_name).replace("{{PACKAGE_NAME}}", package_name)
    )
    escaped = html.escape(expanded, quote=False)
    escaped = re.sub(
        r"https://[^\s<]+[^\s<.,;)]",
        lambda m: f'<a href="{m.group(0)}">{m.group(0)}</a>',
        escaped,
    )
    escaped = re.sub(
        r"\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b",
        lambda m: f'<a href="mailto:{m.group(0)}">{m.group(0)}</a>',
        escaped,
    )
    return escaped


def render_section(section: dict, app_name: str, package_name: str) -> str:
    section_id = html.escape(section["id"], quote=True)
    title = html.escape(section["title"])
    badge = html.escape(section["badge"])
    badge_class = BADGE_CLASSES.get(section["category"], "badge-security")
    items_html = "\n".join(
        f'        <li><strong>{html.escape(item["label"])}.</strong> '
        f'{format_text(item["text"], app_name, package_name)}</li>'
        for item in section["items"]
    )
    return (
        f'    <section class="card" id="{section_id}">\n'
        f'      <div class="section-header">\n'
        f"        <h2>{title}</h2>\n"
        f'        <span class="badge {badge_class}">{badge}</span>\n'
        f"      </div>\n"
        f"      <ul>\n"
        f"{items_html}\n"
        f"      </ul>\n"
        f"    </section>"
    )


def render_html(policy: dict, app_name: str, package_name: str) -> str:
    escaped_app = html.escape(app_name)
    escaped_package = html.escape(package_name)
    escaped_developer = html.escape(policy["developer"])
    escaped_date = html.escape(policy["effectiveDate"])
    summary_html = "\n".join(
        f"      <p>{format_text(paragraph, app_name, package_name)}</p>"
        for paragraph in policy["shortVersion"]
    )
    sections_html = "\n\n".join(
        render_section(section, app_name, package_name)
        for section in policy["sections"]
    )
    return (
        "<!DOCTYPE html>\n"
        '<html lang="en">\n'
        "<head>\n"
        '  <meta charset="utf-8">\n'
        '  <meta name="viewport" content="width=device-width, initial-scale=1">\n'
        f"  <title>Privacy Policy - {escaped_app}</title>\n"
        "  <style>\n"
        f"{STYLE}\n"
        "  </style>\n"
        "</head>\n"
        "<body>\n"
        "  <main>\n"
        "    <header>\n"
        f"      <h1>Privacy Policy for {escaped_app}</h1>\n"
        f'      <p class="meta">Package: {escaped_package} | Developer: {escaped_developer} | Effective date: {escaped_date}</p>\n'
        "    </header>\n\n"
        '    <section class="summary" aria-label="The short version">\n'
        "      <h2>The short version</h2>\n"
        f"{summary_html}\n"
        "    </section>\n\n"
        f"{sections_html}\n\n"
        "    <footer>\n"
        f"      Effective {escaped_date}. {escaped_app}.\n"
        "    </footer>\n"
        "  </main>\n"
        "</body>\n"
        "</html>\n"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate privacy policy HTML from data_policy.json.")
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    args = parser.parse_args()

    app_name = read_match(SETTINGS_FILE, r'rootProject\.name\s*=\s*"([^"]+)"')
    package_name = read_match(APP_GRADLE_FILE, r'val defaultApplicationId\s*=\s*"([^"]+)"')
    policy = json.loads(args.source.read_text(encoding="utf-8"))
    rendered = render_html(policy, app_name, package_name)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(rendered, encoding="utf-8")


if __name__ == "__main__":
    main()
