import argparse
import json
import sys

from source_scope import parse_scope, source_files

from check_failure_results import function_scopes
from check_viewmodels import qualified, resolve, source_model


FORBIDDEN_EFFECTS = {
    'androidx.compose.runtime.SideEffect',
    'androidx.compose.runtime.LaunchedEffect',
    'androidx.compose.runtime.DisposableEffect',
    'androidx.compose.runtime.produceState',
    'androidx.compose.runtime.RememberObserver',
    'androidx.compose.runtime.DisposableEffectScope',
    'androidx.compose.runtime.DisposableEffectResult',
    'androidx.compose.runtime.ProduceStateScope',
    'androidx.lifecycle.compose.LifecycleEventEffect',
    'androidx.lifecycle.compose.LifecycleStartEffect',
    'androidx.lifecycle.compose.LifecycleResumeEffect',
    'androidx.lifecycle.compose.LifecycleStartStopEffectScope',
    'androidx.lifecycle.compose.LifecycleResumePauseEffectScope',
    'androidx.lifecycle.compose.LifecyclePauseOrDisposeEffectResult',
    'androidx.lifecycle.compose.LifecycleStopOrDisposeEffectResult',
}
FORBIDDEN_MEMBERS = {'recordSideEffect'}
WILDCARD_PACKAGES = {'androidx.compose.runtime', 'androidx.lifecycle.compose'}
MESSAGE = (
    'Avoid Compose effects and effect helpers. Move application logic to the owning ViewModel, '
    'use declarative Compose APIs or direct event handlers, or record a narrowly scoped exemption with a reason.'
)


def load_exemptions(root, module=None):
    config_path = root / 'android-tooling.json'
    if not config_path.is_file():
        return {}, []
    config = json.loads(config_path.read_text(encoding='utf-8'))
    raw = config.get('composeEffectExemptions', [])
    if not isinstance(raw, list):
        return {}, [f'{config_path.relative_to(root)}: composeEffectExemptions must be a JSON array.']
    exemptions = {}
    errors = []
    for index, entry in enumerate(raw):
        if not isinstance(entry, dict):
            errors.append(f'{config_path.relative_to(root)}: composeEffectExemptions[{index}] must be an object.')
            continue
        path = entry.get('path')
        owner = entry.get('owner')
        effect = entry.get('effect')
        count = entry.get('count')
        reason = entry.get('reason')
        if (
            not isinstance(path, str) or not path.strip()
            or not isinstance(owner, str) or not owner.strip()
            or not isinstance(effect, str) or not effect.strip()
            or not isinstance(count, int) or isinstance(count, bool) or count <= 0
            or not isinstance(reason, str) or not reason.strip()
        ):
            errors.append(
                f'{config_path.relative_to(root)}: composeEffectExemptions[{index}] must specify non-empty '
                'path, owner, effect, positive integer count, and reason.'
            )
            continue
        normalized_path = path.replace('\\', '/')
        if module is not None and not normalized_path.startswith(f'{module}/'):
            continue
        key = (normalized_path, owner, effect)
        if key in exemptions:
            errors.append(f'{config_path.relative_to(root)}: Duplicate composeEffectExemptions entry for {normalized_path} ({owner}, {effect}).')
            continue
        exemptions[key] = (count, reason.strip())
    return exemptions, errors


def enclosing_owner(functions, index):
    candidates = [fn for fn in functions if fn[3] <= index < fn[4]]
    if not candidates:
        return '<top-level>'
    return max(candidates, key=lambda fn: fn[0])[5]


def check(root, *, module=None):
    exemptions, errors = load_exemptions(root, module=module)
    occurrences = {}
    for path in source_files(root, module, include_tests=True):
        relative = path.relative_to(root)
        posix_path = relative.as_posix()
        text, items, matching, package, imports, ignored = source_model(path)
        for target in imports.values():
            if target.endswith('.*') and target[:-2] in WILDCARD_PACKAGES:
                errors.append(f'{relative}:1: Use explicit imports instead of {target}. {MESSAGE}')
        functions = function_scopes(items, matching)
        index = 0
        while index < len(items):
            value, offset = items[index]
            if any(start <= offset < stop for start, stop in ignored):
                index += 1
                continue
            if index > 0 and items[index - 1][0] == '@':
                index += 1
                continue
            name, end = qualified(items, index)
            resolved = resolve(name, package, imports)
            leaf = resolved.rsplit('.', 1)[-1]
            is_member_call = (
                index > 0
                and items[index - 1][0] == '.'
                and value.strip('`') in FORBIDDEN_MEMBERS
                and end < len(items)
                and items[end][0] in {'(', '{', '<'}
            )
            is_direct_forbidden = resolved in FORBIDDEN_EFFECTS
            is_qualified_member = resolved.endswith('.recordSideEffect') and end < len(items) and items[end][0] in {'(', '{', '<'}
            if is_direct_forbidden or is_member_call or is_qualified_member:
                effect = value.strip('`') if is_member_call else leaf
                owner = enclosing_owner(functions, index)
                line = text.count('\n', 0, offset) + 1
                occurrences.setdefault((posix_path, owner, effect), []).append((relative, line))
                index = end
                continue
            index = end
    for key, locations in sorted(occurrences.items()):
        posix_path, owner, effect = key
        exemption = exemptions.get(key)
        if exemption is None:
            for relative, line in locations:
                errors.append(f'{relative}:{line}: Forbidden Compose effect {effect} in {owner}. {MESSAGE}')
        else:
            allowed_count, _ = exemption
            if len(locations) > allowed_count:
                for relative, line in locations[allowed_count:]:
                    errors.append(
                        f'{relative}:{line}: Forbidden Compose effect {effect} in {owner} exceeds '
                        f'exempted count {allowed_count}. {MESSAGE}'
                    )
    for key, (allowed_count, _) in sorted(exemptions.items()):
        actual = len(occurrences.get(key, ()))
        if actual < allowed_count:
            posix_path, owner, effect = key
            errors.append(
                f'android-tooling.json: Stale composeEffectExemptions entry for {posix_path} '
                f'({owner}, {effect}): expected {allowed_count}, found {actual}.'
            )
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Compose effect source check passed.')
