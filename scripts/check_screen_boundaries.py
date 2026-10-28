import argparse
from pathlib import Path
import re
import sys


IGNORED = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
UI = 'com.zoffl.mybot.ui'


def check(root):
    sources = []
    declarations = {}
    for path in sorted(root.rglob('*.kt')):
        text = path.read_text(encoding='utf-8')
        code = IGNORED.sub(lambda match: re.sub(r'[^\n]', ' ', match[0]), text)
        package = re.search(r'^package\s+([\w.]+)', code, re.M)
        if package is None:
            continue
        package = package[1]
        imports = {}
        for match in re.finditer(r'^import\s+([\w.]+)(?:\s+as\s+(\w+))?', code, re.M):
            imports[match[2] or match[1].rsplit('.', 1)[-1]] = match[1]
        for match in re.finditer(r'\b(?:class|interface|object)\s+(\w+)', code):
            declarations[f'{package}.{match[1]}'] = package
        sources.append((path, package, code, imports))
    errors = []
    for path, package, code, imports in sources:
        is_app_state = path.name == 'AppState.kt' and package == UI
        is_view_model = path.name.endswith('ViewModel.kt') and package.startswith(UI + '.')
        is_host = re.search(r'\bNavDisplay\s*\(', code) is not None
        is_activity = re.search(r':\s*(?:ComponentActivity|AppCompatActivity|Activity)\s*\(', code) is not None
        is_business = (
            (package == 'com.zoffl.mybot' or package.startswith('com.zoffl.mybot.')) and
            not package.startswith(UI) and '.di' not in package and not is_activity
        )
        reported = set()
        for match in re.finditer(r'\b[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*', code):
            name = match[0]
            first, *tail = name.split('.')
            resolved = imports.get(first, f'{package}.{first}')
            if name.startswith('com.'):
                resolved = name
            elif tail:
                resolved += '.' + '.'.join(tail)
            candidates = [candidate for candidate in declarations if resolved == candidate or resolved.startswith(candidate + '.')]
            if not candidates:
                continue
            target = max(candidates, key=len)
            target_package = declarations[target]
            target_name = target.rsplit('.', 1)[-1]
            screen_state = target_name.endswith(('ViewModel', 'UiState')) and target_package.startswith(UI)
            route = target_name.endswith(('Destination', 'Route')) and target_package.startswith(UI)
            message = None
            if is_app_state and (target_package.startswith(UI + '.') or screen_state or route):
                message = 'Keep screen state in its owning ViewModel and routes in NavBackStack. AppState may contain shared domain data only.'
            elif is_view_model and screen_state and target_package != package:
                message = 'Inject the shared domain service instead of another screen ViewModel or UI state.'
            elif is_host and (target == UI + '.AppStateService' or not target_package.startswith(UI)):
                message = 'Keep this domain dependency in the owning screen ViewModel. Navigation hosts may only declare entries and navigate.'
            elif is_host and screen_state and (
                target_name.endswith('UiState') or
                re.match(r'\s*\(', code[match.end():]) is not None or
                code[:match.start()].rstrip().endswith('::')
            ):
                message = 'Create the screen ViewModel inside its navigation entry screen instead of constructing it in the navigation host.'
            elif is_business and (screen_state or route):
                message = 'Move this operation behind a domain API. Business services must not depend on screen state or navigation routes.'
            if message and target not in reported:
                reported.add(target)
                line = code.count('\n', 0, match.start()) + 1
                errors.append(f'{path.relative_to(root)}:{line}: {target}: {message}')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1] / 'androidApp/src/main/kotlin')
    errors = check(parser.parse_args().root)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Screens own their UI state and business operations.')
