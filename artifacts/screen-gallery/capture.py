import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

root = Path(__file__).parent
adb = str(Path(os.environ['LOCALAPPDATA']) / 'Android/Sdk/platform-tools/adb.exe')
base = [adb, '-s', 'emulator-5554']
action = sys.argv[1]
if action == 'tap':
    tree = ET.parse(root / 'current.xml')
    matches = [n for n in tree.iter('node') if sys.argv[2] in (n.get('text'), n.get('content-desc'))]
    if not matches:
        raise SystemExit('Target missing: ' + sys.argv[2])
    bounds = [int(v) for v in re.findall(r'\d+', matches[0].get('bounds'))]
    subprocess.run(base + ['shell', 'input', 'tap', str((bounds[0] + bounds[2]) // 2), str((bounds[1] + bounds[3]) // 2)], check=True)
    time.sleep(0.8)
elif action == 'back':
    subprocess.run(base + ['shell', 'input', 'keyevent', '4'], check=True)
    time.sleep(0.8)
elif action in ('capture', 'capture-emulator'):
    name, title, group = sys.argv[2:5]
    target = root / 'screenshots' / (name + '.png')
    if action == 'capture-emulator':
        destination = root / 'emulator-capture' / name
        destination.mkdir(parents=True, exist_ok=True)
        subprocess.run(base + ['emu', 'screenrecord', 'screenshot', str(destination)], check=True, capture_output=True)
        target.write_bytes(max(destination.glob('*.png'), key=lambda p: p.stat().st_mtime_ns).read_bytes())
    else:
        subprocess.run(base + ['shell', 'screencap', '-p', '/sdcard/gallery-current.png'], check=True)
        subprocess.run(base + ['pull', '/sdcard/gallery-current.png', str(target)], check=True, capture_output=True)
    manifest = root / 'screens.json'
    screens = json.loads(manifest.read_text()) if manifest.exists() else []
    screens = [s for s in screens if s['id'] != name]
    screens.append(dict(id=name, title=title, group=group, file='screenshots/' + name + '.png'))
    manifest.write_text(json.dumps(screens, indent=2) + '\n', encoding='ascii')
elif action != 'dump':
    raise SystemExit('Unknown action')
subprocess.run(base + ['shell', 'uiautomator', 'dump', '/sdcard/gallery-window.xml'], check=True, capture_output=True)
subprocess.run(base + ['pull', '/sdcard/gallery-window.xml', str(root / 'current.xml')], check=True, capture_output=True)
for node in ET.parse(root / 'current.xml').iter('node'):
    label = node.get('text') or node.get('content-desc')
    if label:
        print(json.dumps({'label': label, 'bounds': node.get('bounds'), 'enabled': node.get('enabled')}, ensure_ascii=True))
