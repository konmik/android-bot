import argparse
from pathlib import Path
import re
import sys


def check(root):
    errors = []
    ignored = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
    calls = re.compile(r'(?<![\w.])(?:(?:this(?:@\w+)?|org\.koin[\w.]*)\.)?(?:single|singleOf)\s*(?=[<({])')
    reference = re.compile(r'singleOf\s*\(\s*(?:(?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*)?::[A-Za-z_]\w*\s*\)')
    for source in sorted(root.glob('*/src/**/*.kt')):
        text = source.read_text(encoding='utf-8')
        if 'org.koin' not in text:
            continue
        code = ignored.sub(lambda match: re.sub(r'[^\n]', ' ', match[0]), text)
        for call in calls.finditer(code):
            start = code.index('single', call.start(), call.end())
            matched = reference.match(code, start)
            if matched and not code[matched.end():].lstrip().startswith('{'):
                continue
            line = code.count('\n', 0, call.start()) + 1
            errors.append(f'{source.relative_to(root)}:{line}: Use singleOf(::Type) or singleOf(::constructionFunction). Move construction code into the named function.')
        for alias in re.finditer(r'import\s+org\.koin\.[\w.]*\.(?:single|singleOf)\s+as\s+\w+', code):
            line = code.count('\n', 0, alias.start()) + 1
            errors.append(f'{source.relative_to(root)}:{line}: Use Koin imports without aliases so singleOf references remain visible.')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    errors = check(parser.parse_args().root)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Koin singleton registrations use function references.')
