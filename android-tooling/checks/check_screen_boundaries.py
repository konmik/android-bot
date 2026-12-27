import argparse
from bisect import bisect_right
import re
import sys

from source_scope import parse_scope, source_files

from configuration import load

from check_dependency_injection import functions
from check_viewmodels import qualified, resolve, source_model


NAV_KEY = 'androidx.navigation3.runtime.NavKey'
ENTRYPOINT = re.compile(r'.*(?:Screen|Dialog|Dialogs)$')


def type_declarations(items, matching, package, imports):
    scopes = []
    result = []
    for index, (value, offset) in enumerate(items[:-1]):
        if value not in ('class', 'interface', 'object') or not re.fullmatch(r'\w+|`[^`]+`', items[index + 1][0]):
            continue
        name = items[index + 1][0].strip('`')
        cursor = index + 2
        bases = set()
        while cursor < len(items) and items[cursor][0] not in (':', '{', ';', '@', 'class', 'interface', 'object', 'fun', 'val', 'var'):
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        if cursor < len(items) and items[cursor][0] == ':':
            cursor += 1
            while cursor < len(items) and items[cursor][0] not in ('{', ';', '@', 'class', 'interface', 'object', 'fun', 'val', 'var'):
                base, cursor = qualified(items, cursor)
                bases.add(resolve(base, package, imports))
                while cursor < len(items) and items[cursor][0] not in (',', '{', ';', '@', 'class', 'interface', 'object', 'fun', 'val', 'var'):
                    cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
                if cursor >= len(items) or items[cursor][0] != ',':
                    break
                cursor += 1
        parents = [owner for start, end, owner in scopes if start < index < end]
        full_name = '.'.join(filter(None, [package] + parents + [name]))
        result.append((full_name, bases, offset))
        if cursor in matching and items[cursor][0] == '{':
            scopes.append((cursor, matching[cursor], name))
    return result


def parameter_spans(items, matching, start, stop):
    beginning = start + 1
    cursor = beginning
    angles = 0
    while cursor < stop:
        value = items[cursor][0]
        if cursor in matching and value in ('(', '[', '{'):
            cursor = matching[cursor] + 1
            continue
        if value == '<':
            angles += 1
        elif value == '>' and angles:
            angles -= 1
        elif value == ',' and not angles:
            yield beginning, cursor
            beginning = cursor + 1
        cursor += 1
    if beginning < stop:
        yield beginning, stop


def callback_type(items, matching, start, stop):
    if start < stop and items[start][0] == 'suspend':
        start += 1
    if start >= stop or items[start][0] != '(' or start not in matching:
        return None
    closing = matching[start]
    if closing + 3 >= stop or [value for value, _ in items[closing + 1:closing + 3]] != ['-', '>']:
        return None
    arguments = []
    for first, last in parameter_spans(items, matching, start, closing):
        argument = ''.join(value for value, _ in items[first:last])
        arguments.append(argument.split(':', 1)[-1].rstrip('?'))
    result, _ = qualified(items, closing + 3)
    return arguments, result


def check(root, *, module=None):
    config = load(root, 'namespace', 'uiPackage', module=module)
    module_configs = {
        name: load(root, 'namespace', 'uiPackage', module=name)
        for name in config.get('modules', {})
    } if module is None else {}
    paths = source_files(root, module, include_tests=False)
    models = {path: source_model(path) for path in paths}
    declarations = {}
    value_types = set()
    aliases = {}
    bases = {}
    screen_packages = set()
    entrypoints = {}
    callback_aliases = {}
    for path, (text, items, matching, package, imports, _) in models.items():
        found = list(functions(items, matching, imports))
        entrypoints[path] = [declaration for declaration in found if declaration[3] and ENTRYPOINT.fullmatch(declaration[0])]
        if entrypoints[path] or path.stem.endswith(('Screen', 'Dialog', 'Dialogs')):
            screen_packages.add(package)
        for name, parents, offset in type_declarations(items, matching, package, imports):
            declarations[name] = (package, 'type', offset)
            declaration_index = next(index for index, item in enumerate(items) if item[1] == offset)
            if declaration_index and items[declaration_index - 1][0] in ('data', 'enum', 'value', 'sealed'):
                value_types.add(name)
            bases[name] = parents
        depth = 0
        for index, (value, offset) in enumerate(items[:-1]):
            if value in ('{', '(', '['):
                depth += 1
            elif value in ('}', ')', ']'):
                depth -= 1
            elif depth == 0 and value in ('fun', 'val', 'var') and re.fullmatch(r'\w+|`[^`]+`', items[index + 1][0]):
                name = items[index + 1][0].strip('`')
                declarations[f'{package}.{name}'] = (package, value, offset)
            elif value == 'typealias' and index + 3 < len(items) and items[index + 2][0] == '=':
                target, _ = qualified(items, index + 3)
                alias = f'{package}.{items[index + 1][0]}'
                callback = callback_type(items, matching, index + 3, len(items))
                if callback is not None:
                    arguments, result = callback
                    callback_aliases[alias] = ([resolve(argument, package, imports) for argument in arguments], result)
                else:
                    aliases[alias] = resolve(target, package, imports)
    aliases = {name: name for name in declarations} | aliases
    for _ in range(len(aliases)):
        normalized = {name: aliases.get(resolve(target, declarations.get(name, (name.rsplit('.', 1)[0],))[0], {}, aliases), target) for name, target in aliases.items()}
        if normalized == aliases:
            break
        aliases = normalized
    callback_aliases = {name: ([resolve(argument, name.rsplit('.', 1)[0], {}, aliases) for argument in arguments], result) for name, (arguments, result) in callback_aliases.items()}
    routes = {NAV_KEY}
    for _ in range(len(bases)):
        additions = {name for name, parents in bases.items() if any(aliases.get(parent, parent) in routes or any(parent.startswith(route + '.') for route in routes) for parent in parents)}
        if additions <= routes:
            break
        routes.update(additions)

    def destination(name):
        return name in routes or any(name.startswith(route + '.') for route in routes)

    errors = []
    for path, (text, items, matching, package, imports, ignored) in models.items():
        path_config = module_configs.get(path.relative_to(root).parts[0], config)
        ui = path_config['uiPackage']
        namespace = path_config['namespace']
        file_types = type_declarations(items, matching, package, imports)
        is_shared_state = package not in screen_packages and any(name.rsplit('.', 1)[-1].endswith('State') for name, _, _ in file_types)
        is_host = any((value == 'NavDisplay' or imports.get(value) == 'androidx.navigation3.ui.NavDisplay') and index + 1 < len(items) and items[index + 1][0] in ('(', '{') for index, (value, _) in enumerate(items))
        is_activity = any(parent in {'androidx.activity.ComponentActivity', 'androidx.appcompat.app.AppCompatActivity', 'android.app.Activity'} for name, parents, _ in file_types for parent in parents)
        is_root = 'di' in package.split('.') or is_activity
        is_screen = package in screen_packages
        shared_ui = package.startswith(ui) and not (is_screen or is_host or is_root)
        is_background = any(parent in {'android.app.Service', 'android.content.BroadcastReceiver'} or name.endswith(('Service', 'Repository')) for name, parents, _ in file_types for parent in (parents or {''}))
        is_business = (package == namespace or package.startswith(namespace + '.')) and not (is_screen or is_host or is_root) and (not package.startswith(ui) or is_background)
        reported = set()
        ignored_starts = [start for start, _ in ignored]

        def report(offset, target, message):
            if target not in reported:
                reported.add(target)
                errors.append(f'{path.relative_to(root)}:{text.count(chr(10), 0, offset) + 1}: {target}: {message}')

        for import_index, (value, offset) in enumerate(items):
            if value == 'import' and import_index + 1 < len(items):
                target, end = qualified(items, import_index + 1)
                wildcard = end + 1 < len(items) and items[end][0] == '.' and items[end + 1][0] == '*'
                if wildcard and target in screen_packages and (target != package or is_business):
                    report(offset, target + '.*', 'Use explicit Destination imports instead of wildcard imports across screen boundaries.')
        index = 0
        while index < len(items):
            value, offset = items[index]
            name, end = qualified(items, index)
            pos = bisect_right(ignored_starts, offset) - 1
            if pos >= 0 and offset < ignored[pos][1]:
                index = end
                continue
            resolved = resolve(name, package, imports, aliases)
            target = None
            candidate = resolved
            while candidate:
                if candidate in declarations:
                    target = candidate
                    break
                dot = candidate.rfind('.')
                if dot == -1:
                    break
                candidate = candidate[:dot]
            if target is not None:
                target_package, kind, _ = declarations[target]
                target_name = target.rsplit('.', 1)[-1]
                screen_owned = target_package in screen_packages
                route = destination(target)
                message = None
                if is_shared_state and (screen_owned or route):
                    message = 'Keep screen state in its owning ViewModel and routes in NavBackStack. Component state may contain shared domain data only.'
                elif is_screen and not is_host and screen_owned and target_package != package and not route:
                    message = 'Keep this declaration in its owning screen. Pass arguments with Destination objects or use shared components and external gateways.'
                elif is_host and (not target_package.startswith(ui) or kind == 'type' and not route and not target_name.endswith('ViewModel') and target not in value_types):
                    message = 'Keep this domain dependency in the owning screen ViewModel. Navigation hosts may only declare entries and navigate.'
                elif is_host and screen_owned and not route and not (kind == 'fun' and (ENTRYPOINT.fullmatch(target_name) or target_package == package)):
                    if not target_name.endswith('ViewModel') or end < len(items) and items[end][0] == '(':
                        message = 'Navigation hosts may launch screens with Destinations, but screen state belongs to the owning ViewModel.'
                elif ((is_business or shared_ui) and screen_owned and not route) or (is_business and route):
                    message = 'Keep reusable components and external gateways independent of screen declarations and navigation routes.'
                if message and not is_root:
                    report(offset, target, message)
            index = end
        for name, start, stop, _ in entrypoints[path]:
            for first, last in parameter_spans(items, matching, start, stop):
                colon = next((index for index in range(first, last) if items[index][0] == ':'), None)
                if colon is None or colon + 1 >= last:
                    continue
                callback = callback_type(items, matching, colon + 1, last)
                if callback is not None:
                    arguments, result = callback
                    arguments = [resolve(argument, package, imports, aliases) for argument in arguments]
                else:
                    argument, _ = qualified(items, colon + 1)
                    callback = callback_aliases.get(resolve(argument, package, imports, aliases))
                    if callback is None:
                        continue
                    arguments, result = callback
                if result not in ('Unit', 'kotlin.Unit') or any(not destination(argument) for argument in arguments):
                    report(items[first][1], name + '.' + items[first][0], 'Pass navigation arguments as a Destination object. Screen callbacks may carry Destinations or no arguments and must return Unit.')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Screens receive ViewModel state; shared components and external gateways stay independent.')
