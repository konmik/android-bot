import argparse
import os
from pathlib import Path
import sys

from source_scope import parse_scope

from check_composition import tokens


SOURCE_SUFFIXES = frozenset({'.gradle', '.groovy', '.java', '.kt', '.kts'})
GENERATED_DIRECTORIES = frozenset({
    '.cxx', '.externalNativeBuild', '.git', '.gradle', '.idea', '.kotlin', '.qodana', '__pycache__', 'captures', 'node_modules',
})
ROOT_IGNORED_DIRECTORIES = frozenset({'info', 'temp', 'vendor'})


def source_paths(root):
    for location, directories, filenames in os.walk(root):
        directory = Path(location)
        if directory != root and ('.git' in directories or '.git' in filenames):
            directories.clear()
            continue
        ignored = GENERATED_DIRECTORIES
        if directory == root:
            ignored |= ROOT_IGNORED_DIRECTORIES
        if 'src' not in directory.relative_to(root).parts:
            ignored |= {'build'}
        directories[:] = [name for name in directories if name not in ignored]
        for name in filenames:
            path = directory / name
            if path.suffix in SOURCE_SUFFIXES:
                yield path


def check(root, *, module=None):
    errors = []
    directory = root if module is None else root / module
    for source in sorted(source_paths(directory)):
        text = source.read_text(encoding='utf-8')
        for value, offset in tokens(text, templates=source.suffix != '.java',
                                    groovy=source.suffix in {'.gradle', '.groovy'},
                                    nested_comments=source.suffix in {'.kt', '.kts'}):
            if value.strip('`') == 'AutoCloseable':
                line = text.count('\n', 0, offset) + 1
                errors.append(f'{source.relative_to(root)}:{line}: Remove the direct AutoCloseable reference.')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('AutoCloseable source check passed.')
