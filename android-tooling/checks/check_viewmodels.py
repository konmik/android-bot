import argparse
import re
import sys

from source_scope import parse_scope, source_files

from check_composition import tokens
from check_dependency_injection import direct_in_span, pairs, functions


REGISTRATIONS = {'org.koin.core.module.dsl.viewModel', 'org.koin.core.module.dsl.viewModelOf'}
MANUAL = {
    'androidx.activity.viewModels',
    'androidx.fragment.app.viewModels',
    'androidx.fragment.app.activityViewModels',
    'androidx.lifecycle.viewmodel.compose.viewModel',
    'androidx.lifecycle.ViewModelProvider',
    'androidx.lifecycle.viewmodel.initializer',
    'androidx.lifecycle.viewmodel.viewModelFactory',
}
MESSAGE = 'Declare ViewModels with Koin viewModelOf and obtain them with koinViewModel or the Koin Activity delegate.'


IDENT_RE = re.compile(r'\w+|`[^`]+`')


def qualified(items, index):
    name = items[index][0].strip('`')
    end = index + 1
    while end + 1 < len(items) and items[end][0] == '.' and IDENT_RE.fullmatch(items[end + 1][0]):
        name += '.' + items[end + 1][0].strip('`')
        end += 2
    return name, end


def reference_name(items, index):
    name, _ = qualified(items, index)
    if index >= 3 and items[index - 1][0] == ':' and items[index - 2][0] == ':' and re.fullmatch(r'\w+|`[^`]+`', items[index - 3][0]):
        start = index - 3
        while start >= 2 and items[start - 1][0] == '.':
            start -= 2
        owner, _ = qualified(items, start)
        return owner + '.' + name
    return name


def source_model(path):
    text = path.read_text(encoding='utf-8')
    items = list(tokens(text))
    imports = {}
    ignored = []
    package = ''
    length = len(items)
    index = 0
    while index < length:
        value, offset = items[index]
        if value in ('package', 'import') and index + 1 < length:
            prev_end = 0 if index == 0 else items[index - 1][1] + len(items[index - 1][0])
            line_start = text.rfind('\n', 0, offset) + 1
            if index == 0 or items[index - 1][0] == ';' or prev_end <= line_start:
                target, end = qualified(items, index + 1)
                if end + 1 < length and items[end][0] == '.' and items[end + 1][0] == '*':
                    target += '.*'
                    end += 2
                alias = None
                if value == 'import' and end + 1 < length and items[end][0] == 'as' and items[end + 1][0].isidentifier():
                    alias = items[end + 1][0]
                    end += 2
                stop_offset = items[end - 1][1] + len(items[end - 1][0])
                if end < length and items[end][0] == ';':
                    stop_offset = items[end][1] + 1
                    end += 1
                ignored.append((offset, stop_offset))
                if value == 'package':
                    package = target
                else:
                    imports[alias or target.rsplit('.', 1)[-1]] = target
                index = end
                continue
        elif value == 'typealias' and index + 3 < length and items[index + 2][0] == '=':
            target, end = qualified(items, index + 3)
            if items[index + 1][0].isidentifier() and target:
                imports[items[index + 1][0]] = target
        index += 1
    return text, items, pairs(items), package, imports, ignored


def resolve(name, package, imports, aliases=None):
    seen = set()
    while name not in seen:
        seen.add(name)
        first, *tail = name.split('.')
        if first not in imports:
            local = '.'.join(filter(None, (package, name)))
            name = local if '.' not in name or local in (aliases or {}) else name
            return (aliases or {}).get(name, name)
        name = '.'.join([imports[first]] + tail)
    return name


def declarations(items, matching, package, imports):
    result = []
    scopes = []
    for index, (value, _) in enumerate(items[:-1]):
        if value != 'class' or not re.fullmatch(r'\w+|`[^`]+`', items[index + 1][0]):
            continue
        name = items[index + 1][0].strip('`')
        cursor = index + 2
        while cursor < len(items) and items[cursor][0] not in (':', '{', ';', 'class', 'fun', 'val', 'var'):
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        bases = set()
        if cursor < len(items) and items[cursor][0] == ':':
            cursor += 1
            while cursor < len(items) and items[cursor][0] not in ('{', ';', 'class', 'fun', 'val', 'var'):
                base, cursor = qualified(items, cursor)
                bases.add(resolve(base, package, imports))
                while cursor < len(items) and items[cursor][0] not in (',', '{', ';', 'class', 'fun', 'val', 'var'):
                    cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
                if cursor >= len(items) or items[cursor][0] != ',':
                    break
                cursor += 1
        body = cursor
        while body < len(items) and items[body][0] not in ('{', ';', 'class', 'fun', 'val', 'var'):
            body = matching[body] + 1 if body in matching else body + 1
        if body in matching and items[body][0] == '{':
            scopes.append((body, matching[body], name))
        parents = [owner for start, end, owner in scopes if start < index < end]
        end = matching.get(body, body)
        result.append((index + 1, '.'.join(filter(None, [package] + parents + [name])), bases, body, end))
    return result


def target_name(name, index, package, imports, aliases, scopes):
    resolved = resolve(name, package, imports, aliases)
    if '.' not in name and name not in imports:
        for _, owner, _, start, stop in reversed(scopes):
            if start < index < stop and owner + '.' + name in aliases:
                return aliases[owner + '.' + name]
    return resolved


def check(root, *, module=None):
    sources = source_files(root, module, include_tests=False)
    models = {path: source_model(path) for path in sources}
    aliases = {}
    all_declarations = {}
    for path, (_, items, matching, package, imports, _) in models.items():
        all_declarations[path] = declarations(items, matching, package, imports)
        aliases.update({name: name for _, name, _, _, _ in all_declarations[path]})
    for _, items, _, package, imports, _ in models.values():
        for index, (value, _) in enumerate(items[:-3]):
            if value == 'typealias' and items[index + 2][0] == '=':
                target, _ = qualified(items, index + 3)
                aliases['.'.join(filter(None, (package, items[index + 1][0])))] = resolve(target, package, imports)
    for _ in range(len(aliases)):
        aliases = {name: aliases.get(target, target) for name, target in aliases.items()}
    viewmodels = {}
    declaration_names = {}
    for path, (_, items, matching, package, imports, _) in models.items():
        found = all_declarations[path]
        declaration_names[path] = {index for index, _, _, _, _ in found}
        for index, name, bases, _, _ in found:
            if any(aliases.get(base, base) == 'androidx.lifecycle.ViewModel' for base in bases):
                viewmodels[name] = (path, items[index][1])
    factory_bodies = {}
    factory_targets = {}
    for path, (_, items, matching, package, imports, _) in models.items():
        for name, start, end, _ in functions(items, matching, imports):
            cursor = end + 1
            while cursor < len(items) and items[cursor][0] not in ('=', '{', 'fun', 'class', ';'):
                cursor += 1
            if cursor >= len(items) or items[cursor][0] != '=':
                continue
            body = cursor + 1
            reference, stop = qualified(items, body)
            target = resolve(reference, package, imports, aliases)
            if target in viewmodels and stop in matching and items[stop][0] == '(':
                key = package + '.' + name
                factory_targets[key] = target
                factory_bodies[key] = (path, body, matching[stop] + 1)
    registered_factories = set()
    for path, (_, items, matching, package, imports, _) in models.items():
        for index, (value, _) in enumerate(items):
            if value != 'viewModelOf' or imports.get(value) != 'org.koin.core.module.dsl.viewModelOf':
                continue
            cursor = index + 1
            if cursor not in matching:
                continue
            for candidate in range(cursor + 1, matching[cursor]):
                if items[candidate - 1][0] == ':' and items[candidate - 2][0] == ':':
                    target = resolve(reference_name(items, candidate), package, imports, aliases)
                    if target in factory_targets:
                        registered_factories.add(target)
    registered = {factory_targets[target] for target in registered_factories}
    errors = []
    for path, (text, items, matching, package, imports, ignored) in models.items():
        for target in imports.values():
            if target.endswith('.*') and target.startswith(('androidx.lifecycle.', 'androidx.activity.', 'androidx.fragment.')):
                errors.append(f'{path.relative_to(root)}:1: Use explicit AndroidX imports so ViewModel construction remains visible. {MESSAGE}')
        allowed = set()
        bodies = [(start, stop) for target, (owner, start, stop) in factory_bodies.items() if owner == path and target in registered_factories]
        index = 0
        while index < len(items):
            name, end = qualified(items, index)
            resolved = target_name(name, index, package, imports, aliases, all_declarations[path])
            if resolved in REGISTRATIONS and not any(start <= items[index][1] < stop for start, stop in ignored):
                cursor = end
                if cursor < len(items) and items[cursor][0] == '<':
                    depth = 1
                    cursor += 1
                    while cursor < len(items) and depth:
                        depth += (items[cursor][0] == '<') - (items[cursor][0] == '>')
                        cursor += 1
                if cursor in matching and items[cursor][0] == '(':
                    stop = matching[cursor]
                    if resolved.endswith('viewModelOf'):
                        for candidate in range(cursor + 1, stop):
                            if items[candidate - 1][0] == ':' and items[candidate - 2][0] == ':':
                                reference = reference_name(items, candidate)
                                target = target_name(reference, candidate, package, imports, aliases, all_declarations[path])
                                if target in viewmodels:
                                    registered.add(target)
                                    allowed.add(candidate)
                    cursor = stop + 1
                if resolved.endswith('.viewModel') and cursor in matching and items[cursor][0] == '{':
                    bodies.append((cursor + 1, matching[cursor]))
            index = end
        index = 0
        while index < len(items):
            value, offset = items[index]
            name, end = qualified(items, index)
            if index >= 2 and items[index - 1][0] == ':' and items[index - 2][0] == ':':
                name = reference_name(items, index)
            if any(start <= offset < stop for start, stop in ignored):
                index = end
                continue
            resolved = target_name(name, index, package, imports, aliases, all_declarations[path])
            if any(resolved == api or resolved.startswith(api + '.') for api in MANUAL):
                errors.append(f'{path.relative_to(root)}:{text.count(chr(10), 0, offset) + 1}: {MESSAGE}')
            if resolved == 'androidx.lifecycle.ViewModel' and end < len(items) and items[end][0] == '(':
                header = any(start < index < body for start, _, _, body, _ in all_declarations[path])
                if not header and not any(direct_in_span(items, index, span) for span in bodies):
                    errors.append(f'{path.relative_to(root)}:{text.count(chr(10), 0, offset) + 1}: {MESSAGE}')
            if resolved in viewmodels and index not in declaration_names[path]:
                cursor = end
                if cursor < len(items) and items[cursor][0] == '<':
                    depth = 1
                    cursor += 1
                    while cursor < len(items) and depth:
                        depth += (items[cursor][0] == '<') - (items[cursor][0] == '>')
                        cursor += 1
                call = cursor < len(items) and items[cursor][0] == '('
                reference = index >= 2 and items[index - 1][0] == ':' and items[index - 2][0] == ':'
                if call or reference:
                    if index in allowed or call and any(direct_in_span(items, index, span) for span in bodies):
                        registered.add(resolved)
                    else:
                        errors.append(f'{path.relative_to(root)}:{text.count(chr(10), 0, offset) + 1}: {MESSAGE}')
            index = end
    for name, (path, offset) in viewmodels.items():
        if name not in registered:
            text = models[path][0]
            errors.append(f'{path.relative_to(root)}:{text.count(chr(10), 0, offset) + 1}: {name} has no Koin ViewModel declaration. {MESSAGE}')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('ViewModels are declared and created through Koin.')
