import argparse
import sys

from source_scope import parse_scope, source_files


MAX_LINES = 500


def line_count(text):
    return len(text.splitlines())


def check(root, *, module=None, max_lines=MAX_LINES):
    errors = []
    for source in source_files(root, module):
        text = source.read_text(encoding='utf-8')
        lines = line_count(text)
        if lines > max_lines:
            errors.append(
                f'{source.relative_to(root)}:{lines}: Kotlin file has {lines} lines (maximum {max_lines}). '
                f'Split cohesive components, helpers, or tests into separate files of at most {max_lines} lines.'
            )
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--max-lines', type=int, default=MAX_LINES)
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module, max_lines=arguments.max_lines)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print(f'Kotlin files have at most {arguments.max_lines} lines.')
