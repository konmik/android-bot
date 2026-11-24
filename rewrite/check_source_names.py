import argparse
import re
import sys
from pathlib import Path


SOURCE_SUFFIXES = {'.java', '.kt', '.kts', '.xml'}
FORBIDDEN_NAME = re.compile('rewrite', re.IGNORECASE)


def check(root):
    for path in sorted((root / 'src').rglob('*')):
        if path.suffix.lower() not in SOURCE_SUFFIXES or not path.is_file():
            continue
        with path.open(encoding='utf-8') as source:
            for line_number, line in enumerate(source, 1):
                for match in FORBIDDEN_NAME.finditer(line):
                    yield (
                        f'{path.relative_to(root).as_posix()}:{line_number}:{match.start() + 1}: '
                        'Use a permanent name instead of "rewrite".'
                    )


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path.cwd())
    errors = list(check(parser.parse_args().root))
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Android source names passed.')
