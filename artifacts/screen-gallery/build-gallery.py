import html
import json
import re
import struct
from pathlib import Path
from urllib.parse import quote


def read_app_name(repo_root):
    settings = (repo_root / "settings.gradle.kts").read_text(encoding="utf-8")
    match = re.search(r'^\s*rootProject\.name\s*=\s*"([^"]+)"', settings, re.MULTILINE)
    if not match or not match.group(1).strip():
        raise ValueError("settings.gradle.kts must define rootProject.name")
    return match.group(1)


root = Path(__file__).resolve().parent
app_name = html.escape(read_app_name(root.parents[1]))
screens = json.loads((root / "screens.json").read_text(encoding="utf-8-sig"))
if not isinstance(screens, list) or not screens:
    raise ValueError("screens.json must contain a nonempty array of screens")

groups = {}
ids = set()
for screen in screens:
    for field in ("id", "title", "group", "file"):
        if not isinstance(screen.get(field), str) or not screen[field].strip():
            raise ValueError(f"Each screen requires a nonempty {field}")
    if screen["id"] in ids:
        raise ValueError(f"Duplicate screen ID {screen['id']}")
    ids.add(screen["id"])
    image_path = (root / screen["file"]).resolve()
    if not image_path.is_relative_to(root / "screenshots"):
        raise ValueError("Screenshot paths must be inside screenshots/")
    with image_path.open("rb") as image:
        header = image.read(24)
    if header[:8] != b"\x89PNG\r\n\x1a\n" or len(header) != 24:
        raise ValueError(f"Invalid PNG {screen['file']}")
    screen["width"], screen["height"] = struct.unpack(">II", header[16:24])
    groups.setdefault(screen["group"], []).append(screen)

navigation = []
sections = []
number = 0
for group_number, (group, members) in enumerate(groups.items(), 1):
    group_id = f"group-{group_number}"
    group_label = html.escape(group)
    navigation.append(
        f'<a href="#{group_id}">{group_label}<span>{len(members)}</span></a>'
    )
    cards = []
    for screen in members:
        number += 1
        title = html.escape(screen["title"])
        source = html.escape(quote(screen["file"].replace("\\", "/"), safe="/"))
        cards.append(
            f'<article class="card"><a class="image-link" href="{source}" '
            f'aria-label="Open {title} at full resolution">'
            f'<img src="{source}" alt="{title} screen" '
            f'width="{screen["width"]}" height="{screen["height"]}" '
            f'loading="lazy" decoding="async"></a>'
            f'<div class="caption"><span class="number">{number:02d}</span>'
            f'<h3><a href="{source}">{title}</a></h3></div></article>'
        )
    sections.append(
        f'<section id="{group_id}" aria-labelledby="{group_id}-title">'
        f'<div class="section-heading"><h2 id="{group_id}-title">{group_label}</h2>'
        f'<span>{len(members)} screens</span></div>'
        f'<div class="grid">{"".join(cards)}</div></section>'
    )

page = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="description" content="A gallery of APP_NAME Android app screens.">
<title>APP_NAME | Screen gallery</title>
<style>
:root{color-scheme:light;--ink:#202b24;--muted:#65716a;--line:#dbe2db;--paper:#f3f5ef;--green:#275d3c}
*{box-sizing:border-box}
html{scroll-behavior:smooth;scroll-padding-top:24px}
body{margin:0;background:var(--paper);color:var(--ink);font-family:system-ui,-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;line-height:1.5}
a{color:inherit;text-decoration:none}
a:focus-visible{outline:3px solid var(--green);outline-offset:5px;border-radius:4px}
.skip{position:absolute;top:-80px;left:20px;background:white;padding:12px;z-index:2}
.skip:focus{top:12px}
.wrap{max-width:1500px;margin:0 auto;padding:0 48px}
header{padding:56px 0 34px;border-bottom:1px solid var(--line)}
.eyebrow{margin:0 0 14px;font-size:12px;font-weight:700;letter-spacing:.15em;text-transform:uppercase;color:var(--green)}
h1{font-size:clamp(32px,5vw,62px);font-weight:650;letter-spacing:-.055em;line-height:1.1;margin:0 0 18px}
.intro{max-width:650px;color:var(--muted);font-size:17px;margin:0}
.count{display:inline-block;margin-top:22px;padding:6px 12px;background:#e0e9dd;border-radius:30px;color:var(--green);font-size:13px;font-weight:650}
nav{display:flex;flex-wrap:wrap;gap:8px;margin:28px 0 8px}
nav a{display:flex;gap:12px;align-items:center;padding:8px 13px;border:1px solid var(--line);border-radius:8px;font-size:13px;background:#fafbf7}
nav a:hover{border-color:var(--green);background:#e9efe4}
nav span{color:var(--muted);font-size:11px}
main{padding:12px 0 64px}
section{padding-top:36px}
.section-heading{display:flex;align-items:baseline;justify-content:space-between;gap:16px;margin-bottom:20px}
h2{font-size:22px;letter-spacing:-.025em;font-weight:650;margin:0}
.section-heading>span{color:var(--muted);font-size:12px;white-space:nowrap}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(225px,1fr));gap:26px 22px}
.card{min-width:0;background:#fff;border:1px solid var(--line);border-radius:14px;overflow:hidden;box-shadow:0 4px 14px #20362204}
.image-link{display:block;padding:14px 14px 0;background:#e9ede6}
.image-link:hover{background:#dfe7da}
img{display:block;width:100%;height:auto;border:1px solid #d2d9d0;border-radius:8px 8px 0 0;background:#fff}
.caption{display:flex;align-items:baseline;gap:12px;padding:17px 16px 19px}
.number{font-size:11px;font-variant-numeric:tabular-nums;color:var(--muted)}
h3{font-size:14px;font-weight:600;line-height:1.4;margin:0}
h3 a:hover{text-decoration:underline;text-underline-offset:3px}
footer{padding:22px 0 30px;border-top:1px solid var(--line);font-size:12px;color:var(--muted)}
@media(min-width:1300px){.grid{grid-template-columns:repeat(5,minmax(0,1fr))}}
@media(max-width:650px){.wrap{padding:0 20px}header{padding-top:34px}.grid{grid-template-columns:repeat(2,minmax(0,1fr));gap:16px 12px}.image-link{padding:8px 8px 0}.caption{padding:12px 10px;gap:7px}h3{font-size:12px}.number{font-size:10px}.intro{font-size:15px}}
@media(max-width:360px){.grid{grid-template-columns:1fr}}
@media(prefers-reduced-motion:reduce){html{scroll-behavior:auto}}
</style>
</head>
<body>
<a class="skip" href="#screens">Skip to screens</a>
<header><div class="wrap">
<p class="eyebrow">APP_NAME / Android</p>
<h1>Screen gallery</h1>
<p class="intro">Browse the app's screens and setup dialogs. Select any screenshot to open it at full resolution.</p>
<span class="count">SCREEN_COUNT screenshots</span>
<nav aria-label="Screen groups">NAVIGATION</nav>
</div></header>
<main id="screens" class="wrap">SECTIONS</main>
<footer><div class="wrap"><a href="#">Back to top</a></div></footer>
</body>
</html>
"""
page = page.replace("APP_NAME", app_name)
page = page.replace("SCREEN_COUNT", str(len(screens)))
page = page.replace("NAVIGATION", "".join(navigation))
page = page.replace("SECTIONS", "".join(sections))
output = root / "index.html"
output.write_text(page.encode("ascii", errors="xmlcharrefreplace").decode("ascii"), encoding="ascii")
print(f"Built {output} with {len(screens)} screenshots in {len(groups)} groups.")
