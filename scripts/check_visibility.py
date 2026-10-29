import argparse
from pathlib import Path
import sys

from check_composition import MODIFIERS, skip_annotation, tokens


DECLARATIONS = {'class', 'interface', 'object', 'fun', 'val', 'var', 'typealias', 'constructor', 'get', 'set'}
IDENTIFIER_PREFIXES = {'.', ':', 'as', 'package', 'import', 'val', 'var', 'fun', 'class', 'interface', 'object', 'typealias', '=', 'return', 'throw', 'else', 'is', 'in', '+', '-', '*', '/', '%', '<', '>', '&', '|', '^', '?', '!'}


def internal_modifiers(text):
    items = []
    header_end = 0
    for value, offset in tokens(text, literal_tokens=True):
        if offset < header_end:
            continue
        if value in {'package', 'import'}:
            boundaries = [end for end in (text.find('\n', offset), text.find(';', offset)) if end >= 0]
            header_end = min(boundaries) + 1 if boundaries else len(text)
            items.append((';', offset))
        else:
            items.append((value, offset))
    for index, (value, offset) in enumerate(items):
        if value != 'internal':
            continue
        cursor = index + 1
        while cursor < len(items):
            value = items[cursor][0]
            if value == '@':
                cursor = skip_annotation(items, cursor)
            elif value in MODIFIERS:
                cursor += 1
            else:
                break
        if cursor < len(items) and items[cursor][0] in DECLARATIONS:
            previous = items[index - 1][0] if index else None
            if previous in IDENTIFIER_PREFIXES and not (previous == '>' and items[cursor][0] == 'constructor'):
                continue
            yield offset


def check(root, fix=False):
    errors = []
    for source in sorted(root.glob('*/src/**/*.kt')):
        with source.open(encoding='utf-8', newline='') as stream:
            text = stream.read()
        offsets = list(internal_modifiers(text))
        if fix and offsets:
            for offset in reversed(offsets):
                end = offset + len('internal')
                if end < len(text) and text[end] in ' \t':
                    end += 1
                text = text[:offset] + text[end:]
            source.write_text(text, encoding='utf-8', newline='')
        else:
            for offset in offsets:
                line = text.count('\n', 0, offset) + 1
                errors.append(f'{source.relative_to(root)}:{line}: Remove the internal modifier. This app has one Kotlin module.')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--fix', action='store_true')
    arguments = parser.parse_args()
    errors = check(arguments.root, fix=arguments.fix)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Kotlin declarations use public, protected, or private visibility.')
