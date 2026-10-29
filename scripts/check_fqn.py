import argparse
from pathlib import Path
import re
import sys

from check_composition import tokens
from check_dependency_injection import pairs


KNOWN_PACKAGE_ROOTS = {'android', 'androidx', 'com', 'java', 'javax', 'kotlin', 'kotlinx', 'org', 'io', 'net', 'sun', 'dalvik'}
IDENTIFIER = re.compile(r'\w+|`[^`]+`')


def headers(items):
    ignored = set()
    imports = {}
    package = ''
    insertion = 0
    index = 0
    while index < len(items):
        kind = items[index][0]
        if kind not in ('package', 'import'):
            index += 1
            continue
        start = index
        index += 1
        if index >= len(items) or not IDENTIFIER.fullmatch(items[index][0]):
            continue
        parts = [items[index][0].strip('`')]
        index += 1
        while index + 1 < len(items) and items[index][0] == '.' and (IDENTIFIER.fullmatch(items[index + 1][0]) or items[index + 1][0] == '*'):
            parts.append(items[index + 1][0].strip('`'))
            index += 2
        name = '.'.join(parts)
        alias = parts[-1]
        if kind == 'import' and index + 1 < len(items) and items[index][0] == 'as':
            alias = items[index + 1][0].strip('`')
            index += 2
        if kind == 'package':
            package = name
        else:
            imports[alias] = name
        ignored.update(range(start, index))
        last = index - 1
        if index < len(items) and items[index][0] == ';':
            ignored.add(index)
            last = index
            index += 1
        insertion = max(insertion, items[last][1] + len(items[last][0]))
    return package, imports, ignored, insertion


def value_bindings(items, matching):
    braces = [(start, stop) for start, stop in matching.items() if items[start][0] == '{']
    parentheses = [(start, stop) for start, stop in matching.items() if items[start][0] == '(']
    bindings = []
    for index, (name, _) in enumerate(items):
        if not IDENTIFIER.fullmatch(name):
            continue
        variable = index > 0 and items[index - 1][0] in ('val', 'var')
        parameter = index + 1 < len(items) and items[index + 1][0] == ':' and index > 0 and items[index - 1][0] in ('(', ',')
        if not variable and not parameter:
            continue
        containing = [(start, stop) for start, stop in braces if start < index < stop]
        start, stop = max(containing, default=(0, len(items)))
        header = [(left, right) for left, right in parentheses if left < index < right]
        if header:
            left, right = max(header)
            cursor = right + 1
            while cursor < len(items) and items[cursor][0] not in ('{', '=', ';', 'fun', 'class', 'val', 'var'):
                cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
            if cursor in matching and items[cursor][0] == '{':
                start, stop = cursor, matching[cursor]
            elif cursor < len(items) and items[cursor][0] == '=':
                start = cursor
                stop = cursor + 1
                while stop < len(items) and items[stop][0] not in ('fun', 'class', 'val', 'var', ';', '}'):
                    stop = matching[stop] + 1 if stop in matching else stop + 1
        elif containing:
            start = index
        bindings.append((name.strip('`'), start, stop))
    return bindings


def lambda_body(items, matching, end):
    cursor = end
    if cursor < len(items) and items[cursor][0] == '<':
        depth = 1
        cursor += 1
        while cursor < len(items) and depth:
            depth += (items[cursor][0] == '<') - (items[cursor][0] == '>')
            cursor += 1
    if cursor in matching and items[cursor][0] == '(':
        cursor = matching[cursor] + 1
    return (cursor, matching[cursor]) if cursor in matching and items[cursor][0] == '{' else None


def references(text, roots=KNOWN_PACKAGE_ROOTS):
    items = list(tokens(text))
    package, imports, ignored, insertion = headers(items)
    matching = pairs(items)
    bindings = value_bindings(items, matching)
    found = []
    index = 0
    while index < len(items):
        value, offset = items[index]
        if index in ignored or value in ('this', 'super') or not IDENTIFIER.fullmatch(value) or index and items[index - 1][0] in ('.', '?'):
            index += 1
            continue
        parts = [value.strip('`')]
        end = index + 1
        while end + 1 < len(items) and items[end][0] == '.' and IDENTIFIER.fullmatch(items[end + 1][0]):
            parts.append(items[end + 1][0].strip('`'))
            end += 2
        if len(parts) >= 2 and parts[0][:1].islower():
            capital = next((position for position, part in enumerate(parts) if part[:1].isupper()), None)
            known = parts[0] in roots or capital is not None and capital >= 2
            type_position = index > 0 and items[index - 1][0] in (':', '<', 'as', 'is')
            bound = parts[0] in imports or not type_position and any(name == parts[0] and start <= index < stop for name, start, stop in bindings)
            if known and not bound:
                stop = capital + 1 if capital is not None else len(parts)
                target = '.'.join(parts[:stop])
                finish = items[index + (stop - 1) * 2][1] + len(items[index + (stop - 1) * 2][0])
                found.append((offset, finish, target))
        index = end
    return found, package, imports, insertion, items


def fix_source(text, roots=KNOWN_PACKAGE_ROOTS):
    found, package, imports, insertion, items = references(text, roots)
    if not found:
        return text
    bindings = dict(imports)
    names = {value.strip('`') for value, _ in items if IDENTIFIER.fullmatch(value)}
    declared = {items[index + 1][0].strip('`') for index, (value, _) in enumerate(items[:-1]) if value in ('class', 'interface', 'object', 'typealias', 'fun', 'val', 'var')}
    targets = {target: alias for alias, target in imports.items() if alias != '*' and alias not in declared}
    _, _, ignored, _ = headers(items)
    qualified_offsets = {offset for start, stop, _ in found for _, offset in items if start <= offset < stop}
    bare_names = {value.strip('`') for index, (value, offset) in enumerate(items) if index not in ignored and offset not in qualified_offsets and IDENTIFIER.fullmatch(value) and not (index >= 2 and items[index - 1][0] == '@' and items[index - 2][0] in {'return', 'break', 'continue'})}
    additions = []
    replacements = []
    matching = pairs(items)
    bodies = []
    for index, (value, _) in enumerate(items):
        if IDENTIFIER.fullmatch(value):
            body = lambda_body(items, matching, index + 1)
            if body:
                bodies.append((value.strip('`'), *body))
    for start, stop, target in found:
        if target not in targets:
            short = target.rsplit('.', 1)[-1]
            owner = target.rsplit('.', 1)[0]
            occupied = short in bindings and bindings[short] != target
            declarations = any(value in ('class', 'interface', 'object', 'typealias', 'fun', 'val', 'var') and index + 1 < len(items) and items[index + 1][0].strip('`') == short for index, (value, _) in enumerate(items))
            alias = short
            if occupied or declarations or short in bare_names:
                prefix = target.split('.')[0] if target.split('.')[0] in {'android', 'java', 'javax', 'kotlin'} else target.split('.')[-2]
                prefix = prefix[:1].upper() + prefix[1:] if short[:1].isupper() else prefix
                alias = prefix + short[:1].upper() + short[1:]
                suffix = 2
                while alias in names or alias in bindings:
                    alias = prefix + short[:1].upper() + short[1:] + str(suffix)
                    suffix += 1
            targets[target] = alias
            bindings[alias] = target
            names.add(alias)
            if owner != package or alias != short:
                additions.append('import ' + target + (' as ' + alias if alias != short else ''))
        alias = targets[target]
        replacements.append((start, stop, alias))
        short = target.rsplit('.', 1)[-1]
        if alias != short:
            end = next((index for index, (_, offset) in enumerate(items) if offset >= stop), len(items))
            body = lambda_body(items, matching, end)
            if body:
                beginning, finish = body
                for index in range(beginning + 1, finish - 1):
                    if items[index][0] == 'return' and items[index + 1][0] == '@' and items[index + 2][0] == short:
                        owners = [(left, right) for name, left, right in bodies if name == short and left < index < right]
                        if max(owners, default=body) == body:
                            offset = items[index + 2][1]
                            replacements.append((offset, offset + len(short), alias))
    newline = '\r\n' if '\r\n' in text else '\n'
    if additions:
        prefix = newline if insertion else ''
        suffix = ('' if text[insertion:].lstrip(' \t').startswith(('\r', '\n')) else newline) if insertion else newline + newline
        replacements.append((insertion, insertion, prefix + newline.join(additions) + suffix))
    for start, stop, replacement in sorted(replacements, reverse=True):
        text = text[:start] + replacement + text[stop:]
    return text


def check(root, fix=False):
    paths = sorted(root.glob('*/src/**/*.kt'))
    roots = set(KNOWN_PACKAGE_ROOTS)
    sources = []
    for path in paths:
        with path.open(encoding='utf-8', newline='') as source:
            text = source.read()
        package, imports, _, _ = headers(list(tokens(text)))
        roots.update(name.split('.')[0] for name in [package, *imports.values()] if '.' in name)
        sources.append((path, text))
    errors = []
    for path, text in sources:
        if fix:
            changed = fix_source(text, roots)
            if changed != text:
                with path.open('w', encoding='utf-8', newline='') as output:
                    output.write(changed)
        else:
            for offset, _, target in references(text, roots)[0]:
                line = text.count('\n', 0, offset) + 1
                errors.append(f'{path.relative_to(root)}:{line}: Import {target} and use its imported name instead of a fully qualified name.')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--fix', action='store_true')
    arguments = parser.parse_args()
    errors = check(arguments.root, fix=arguments.fix)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Kotlin code uses imports instead of fully qualified names.')
