import argparse
from concurrent.futures import ProcessPoolExecutor
import importlib
import os
import sys

from source_scope import parse_scope

CHECK_MODULES = (
    'check_koin',
    'check_screen_boundaries',
    'check_composition',
    'check_data_classes',
    'check_component_architecture',
    'check_dependency_injection',
    'check_viewmodels',
    'check_state_flows',
    'check_static_state',
    'check_auto_closeable',
    'check_visibility',
    'check_fqn',
    'check_failure_results',
    'check_compose_effects',
    'check_file_length',
)


def _run_one(args):
    name, root, module = args
    mod = importlib.import_module(name)
    return mod.check(root, module=module)


def check(root, *, module=None):
    errors = []
    workers = min(len(CHECK_MODULES), os.cpu_count() or 1)
    with ProcessPoolExecutor(max_workers=workers) as executor:
        for found in executor.map(_run_one, [(name, root, module) for name in CHECK_MODULES]):
            if found:
                errors.extend(found)
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print(f'All {len(CHECK_MODULES)} source checks passed.')
