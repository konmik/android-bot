from pathlib import Path


def parse_scope(parser):
    parser.add_argument('--root', type=Path, default=Path.cwd())
    parser.add_argument('--module', help='Limit the check to one directory directly under the repository root.')
    arguments = parser.parse_args()
    module = arguments.module
    if module is not None and (
        Path(module).parts != (module,)
        or module == '..'
        or not (arguments.root / module).is_dir()
    ):
        parser.error('--module must name a directory directly under --root.')
    return arguments


def is_test_source(path):
    parents = path.parts[1:-1]
    if 'src' not in parents[:-1]:
        return False
    source_set = parents[parents.index('src') + 1].lower()
    return source_set.startswith(('test', 'androidtest')) or source_set.endswith('test')


def source_files(root, module, suffix='kt', *, include_tests=True):
    pattern = f'src/**/*.{suffix}'
    files = root.glob(f'*/{pattern}') if module is None else (root / module).glob(pattern)
    if not include_tests:
        files = (path for path in files if not is_test_source(path.relative_to(root)))
    return sorted(files)
