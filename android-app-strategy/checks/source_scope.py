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


def source_files(root, module, suffix='kt', *, include_tests=True):
    pattern = f'src/**/*.{suffix}'
    files = root.glob(f'*/{pattern}') if module is None else (root / module).glob(pattern)
    if not include_tests:
        files = (
            path for path in files
            if not path.relative_to(root).parts[2].lower().startswith(('test', 'androidtest'))
            and not path.relative_to(root).parts[2].lower().endswith('test')
        )
    return sorted(files)
