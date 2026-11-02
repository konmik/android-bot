import argparse
from collections import Counter, defaultdict
from pathlib import Path
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'android-app-strategy/checks'))
from check_composition import tokens


START = re.compile(r'(?m)^(?:@|(?:(?:public|private|internal|protected|data|sealed|enum|value|suspend|inline|tailrec|infix|operator|expect|actual|annotation|const|lateinit|open|abstract|final|fun)\s+)*(?:class|interface|object|typealias|fun|val|var)\b)')
NAME = re.compile(r'\b(?:class|interface|object|typealias)\s+(\w+)|\bfun\s+(?:<[^>]+>\s*)?(?:[\w.<>?,]+\.)?(\w+)\s*\(|\b(?:val|var)\s+(?:[\w.<>?,]+\.)?(\w+)')


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT).decode('utf-8')


def baseline(ref):
    paths = [path for path in git('ls-tree', '-r', '--name-only', ref, '--', 'androidApp/src').splitlines()
             if path.endswith('.kt')]
    objects = subprocess.check_output(['git', 'cat-file', '--batch'], cwd=ROOT,
                                      input=''.join(f'{ref}:{path}\n' for path in paths).encode('utf-8'))
    offset = 0
    for path in paths:
        end = objects.index(b'\n', offset)
        size = int(objects[offset:end].rsplit(b' ', 1)[1])
        offset = end + 1
        yield path, objects[offset:offset + size].decode('utf-8').replace('\r\n', '\n')
        offset += size + 1


def declarations(path, text):
    package = re.search(r'(?m)^package\s+([\w.]+)', text)[1]
    body = re.sub(r'(?m)^(?:package|import)\s+[^\n]*\n?', '', text).strip()
    candidates = {match.start() for match in START.finditer(body)}
    starts = []
    depth = 0
    annotation = None
    for value, offset in tokens(body, templates=False):
        if depth == 0 and offset in candidates:
            if value == '@':
                if annotation is None:
                    annotation = offset
            else:
                starts.append(annotation if annotation is not None else offset)
                annotation = None
        if value in ('(', '[', '{'):
            depth += 1
        elif value in (')', ']', '}'):
            depth -= 1
    if not starts:
        return [(path, package, '', body)] if body else []
    starts[0] = 0
    starts.append(len(body))
    result = []
    for begin, end in zip(starts, starts[1:]):
        block = body[begin:end].strip()
        match = NAME.search(block)
        name = next((group for group in match.groups() if group), '') if match else ''
        result.append((path, package, name, block))
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--base', default='HEAD')
    args = parser.parse_args()
    before = [entry for path, text in baseline(args.base) for entry in declarations(path, text)]
    after = [entry for path in sorted((ROOT / 'androidApp/src').rglob('*.kt'))
             for entry in declarations(path.relative_to(ROOT).as_posix(), path.read_text(encoding='utf-8'))]
    by_name = defaultdict(list)
    for entry in after:
        by_name[entry[2]].append(entry)
    moved = {}
    for path, package, name, body in before:
        candidates = by_name[name]
        exact = [entry for entry in candidates if entry[3] == body]
        same_file = [entry for entry in candidates if Path(entry[0]).name == Path(path).name]
        matches = exact or same_file
        packages = {entry[1] for entry in matches}
        if name and len(packages) == 1 and package not in packages:
            moved[f'{package}.{name}'] = f'{next(iter(packages))}.{name}'
    pattern = re.compile('|'.join(re.escape(name) for name in sorted(moved, key=len, reverse=True)) + r'(?![\w])') if moved else None

    def translated(body):
        return pattern.sub(lambda match: moved[match[0]], body) if pattern else body

    old = Counter(translated(entry[3]) for entry in before)
    new = Counter(entry[3] for entry in after)
    if old != new:
        for label, difference in [('Missing or changed', old - new), ('Added or changed', new - old)]:
            for block, count in difference.items():
                print(f'{label} ({count}): {block.splitlines()[0]}', file=sys.stderr)
        return 1
    print(f'All {len(before)} Kotlin declarations match {args.base} after package and import changes.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
