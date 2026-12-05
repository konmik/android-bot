import argparse

from check_composition import tokens
from check_dependency_injection import pairs
import re
import sys

from source_scope import parse_scope, source_files


VALUE_TYPES = {
    'Any', 'String', 'Char', 'Boolean', 'Byte', 'Short', 'Int', 'Long', 'Float', 'Double', 'Unit', 'Nothing',
    'File', 'Path', 'URI', 'URL', 'Uri', 'UUID', 'Pair', 'Triple', 'Array', 'ByteArray', 'CharArray',
    'IntArray', 'LongArray', 'BooleanArray', 'FloatArray', 'DoubleArray', 'ShortArray',
    'List', 'Set', 'Map', 'Collection', 'Iterable', 'Sequence', 'MutableList', 'MutableSet', 'MutableMap',
    'ArrayList', 'LinkedList', 'HashSet', 'LinkedHashSet', 'HashMap', 'LinkedHashMap', 'TreeMap', 'TreeSet',
    'Duration', 'Instant', 'Date', 'LocalDate', 'LocalTime', 'LocalDateTime', 'ZonedDateTime', 'OffsetDateTime',
    'ZoneId', 'ZoneOffset', 'TimeZone', 'AtomicBoolean', 'AtomicInteger', 'AtomicLong', 'AtomicReference',
    'JsonElement', 'JsonObject', 'JsonArray', 'JsonPrimitive', 'Result',
}
CALLBACK_TYPES = {'Runnable', 'Callable', 'Consumer', 'Supplier', 'Predicate', 'BiConsumer', 'BiFunction', 'UnaryOperator', 'BinaryOperator'}


def constructor_parameters(items, start, end, matching):
    cursor = start + 1
    begin = cursor
    depth = 0
    while cursor <= end:
        value = items[cursor][0] if cursor < end else ','
        if value == '<':
            depth += 1
        elif value == '>' and depth:
            depth -= 1
        if value == ',' and depth == 0:
            parameter = items[begin:cursor]
            colon = next((index for index, item in enumerate(parameter) if item[0] == ':'), None)
            if colon is not None:
                parameter = parameter[colon + 1:]
                default = next((index for index, item in enumerate(parameter) if item[0] == '='), len(parameter))
                if parameter[:default]:
                    yield parameter[:default]
            begin = cursor + 1
        if cursor in matching and value in ('(', '[', '{'):
            cursor = matching[cursor] + 1
        else:
            cursor += 1


def check_dependency_parameters(root, sources):
    declarations = {}
    aliases = {}
    callbacks = CALLBACK_TYPES.copy()
    registered = set()
    functions = {}
    for source in sources:
        if source.relative_to(root).parts[2].lower().startswith(('test', 'androidtest')) or source.relative_to(root).parts[2].lower().endswith('test'):
            continue
        text = source.read_text(encoding='utf-8')
        items = list(tokens(text))
        matching = pairs(items)
        for alias in re.finditer(r'\btypealias\s+(\w+)(?:\s*<[^>]+>)?\s*=\s*([^\n]+)', text):
            aliases[alias[1]] = alias[2]
        for alias in re.finditer(r'\bimport\s+([\w.]+)\s+as\s+(\w+)', text):
            aliases[alias[2]] = alias[1]
        callbacks.update(re.findall(r'\bfun\s+interface\s+(\w+)', text))
        for function in re.finditer(r'\bfun\s+(\w+)\s*\(', text):
            functions[function[1]] = source
        if 'org.koin' in text:
            registered.update(re.findall(r'\b(?:singleOf|factoryOf|viewModelOf)\s*(?:<[^>]+>)?\s*\(\s*::(\w+)', text))
        records = []
        for index, (value, offset) in enumerate(items):
            if value != 'class' or index and items[index - 1][0] == '.' or index + 1 >= len(items):
                continue
            name = items[index + 1][0]
            if not re.fullmatch(r'[A-Za-z_]\w*', name):
                continue
            cursor = index + 2
            while cursor < len(items) and items[cursor][0] not in ('(', '{', ':', ';', 'class', 'fun'):
                cursor += 1
            parameters = []
            if cursor in matching and items[cursor][0] == '(':
                parameters.extend(constructor_parameters(items, cursor, matching[cursor], matching))
                cursor = matching[cursor] + 1
            while cursor < len(items) and items[cursor][0] not in ('{', ';', 'class', 'fun'):
                cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
            record = {'name': name, 'source': source, 'text': text, 'parameters': parameters,
                      'value': index > 0 and items[index - 1][0] in ('data', 'enum', 'annotation'),
                      'body': (cursor, matching[cursor]) if cursor in matching and items[cursor][0] == '{' else None}
            declarations[name] = record
            records.append(record)
        for index, (value, _) in enumerate(items):
            if value != 'constructor' or index + 1 not in matching:
                continue
            owners = [record for record in records if record['body'] and record['body'][0] < index < record['body'][1]]
            if owners:
                owner = min(owners, key=lambda record: record['body'][1] - record['body'][0])
                owner['parameters'].extend(constructor_parameters(items, index + 1, matching[index + 1], matching))
    registered = {aliases.get(name, name).rsplit('.', 1)[-1] for name in registered}
    errors = []
    for name in sorted(registered - declarations.keys()):
        if name in functions:
            source = functions[name]
            errors.append(f'{source.relative_to(root)}: Register the dependency class constructor instead of helper {name}. Move setup into the owning dependency.')
    visited = set()
    pending = list(registered & declarations.keys())
    while pending:
        name = pending.pop()
        if name in visited:
            continue
        visited.add(name)
        record = declarations[name]
        for parameter in record['parameters']:
            expression = ''.join(item[0] for item in parameter)
            expanded = expression
            for _ in range(len(aliases)):
                updated = expanded
                for alias, target in aliases.items():
                    updated = re.sub(r'\b' + re.escape(alias) + r'\b', lambda _: target, updated)
                if updated == expanded:
                    break
                expanded = updated
            outer = re.split(r'[<(?]', expanded, maxsplit=1)[0].rsplit('.', 1)[-1]
            value = outer in VALUE_TYPES or outer in declarations and declarations[outer]['value']
            callback = outer in callbacks or '->' in expanded or re.search(r'\b(?:SuspendFunction|Function)\d*\b', expanded)
            if value or callback:
                line = record['text'].count('\n', 0, parameter[0][1]) + 1
                errors.append(f"{record['source'].relative_to(root)}:{line}: {name} accepts {expression} as a dependency. Inject the class that owns this behavior or IO; keep request data and callbacks in operation methods. Remove alternate constructors that accept values or lambdas.")
            elif outer in declarations:
                pending.append(outer)
    return errors


def check(root, *, module=None):
    sources = source_files(root, module)
    errors = []
    ignored = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
    calls = re.compile(r'(?<![\w.])(?:(?:this(?:@\w+)?|org\.koin[\w.]*)\.)?(?:single|singleOf|factory|factoryOf|scoped|scopedOf|viewModel|viewModelOf)\s*(?=[<({])')
    reference = re.compile(r'(?:singleOf|factoryOf|viewModelOf)\s*(?:<[\w.,\s?]+>\s*)?\(\s*::[A-Za-z_]\w*\s*\)')
    for source in sources:
        text = source.read_text(encoding='utf-8')
        if 'org.koin' not in text:
            continue
        code = ignored.sub(lambda match: re.sub(r'[^\n]', ' ', match[0]), text)
        imports = dict((match[1].rsplit('.', 1)[-1], match[1]) for match in re.finditer(r'import\s+([\w.]+)', code))
        for call in calls.finditer(code):
            leaf = call[0].strip().rsplit('.', 1)[-1]
            imported = imports.get(leaf, '')
            if leaf in {'viewModel', 'viewModelOf'} and imported and (not imported.startswith('org.koin.') or '.ext.android.' in imported):
                continue
            start = call.start()
            if '.' in call[0]:
                start += call[0].rfind('.') + 1
            matched = reference.match(code, start)
            if matched:
                options = code[matched.end():].lstrip()
                if not options.startswith('{') or re.match(r'\{\s*(?:bind\s*<[\w.]+>\s*\(\s*\)\s*)+\}', options):
                    continue
            line = code.count('\n', 0, call.start()) + 1
            errors.append(f'{source.relative_to(root)}:{line}: Use viewModelOf(::ViewModel), singleOf(::Type), or factoryOf(::Type). Move platform setup into the owning class and register its constructor.')
        for alias in re.finditer(r'import\s+org\.koin\.[\w.]*\.(?:single|singleOf|factory|factoryOf|scoped|scopedOf|viewModel|viewModelOf)\s+as\s+\w+', code):
            line = code.count('\n', 0, alias.start()) + 1
            errors.append(f'{source.relative_to(root)}:{line}: Use Koin imports without aliases so registration references remain visible.')
    flow_aliases = {'StateFlow', 'MutableStateFlow'}
    declarations = []
    for source in sources:
        if source.relative_to(root).parts[2].lower().startswith(('test', 'androidtest')):
            continue
        code = ignored.sub(lambda match: re.sub(r'[^\n]', ' ', match[0]), source.read_text(encoding='utf-8'))
        flow_aliases.update(match[1] for match in re.finditer(r'import\s+kotlinx\.coroutines\.flow\.(?:Mutable)?StateFlow\s+as\s+(\w+)', code))
        declarations.extend(re.findall(r'\btypealias\s+(\w+)(?:\s*<[^>]+>)?\s*=\s*([^\n]+)', code))
    for _ in range(len(declarations)):
        flow_aliases.update(name for name, target in declarations if any(re.search(r'\b' + re.escape(alias) + r'\b', target) for alias in flow_aliases.copy()))
    for source in sources:
        if source.relative_to(root).parts[2].lower().startswith(('test', 'androidtest')):
            continue
        text = source.read_text(encoding='utf-8')
        items = list(tokens(text))
        matching = pairs(items)
        aliases = flow_aliases.copy()
        for imported in re.finditer(r'import\s+kotlinx\.coroutines\.flow\.(?:Mutable)?StateFlow\s+as\s+(\w+)', text):
            aliases.add(imported[1])
        for index, (value, offset) in enumerate(items):
            if value != 'class':
                continue
            cursor = index + 2
            while cursor < len(items) and items[cursor][0] not in ('(', '{', ':', ';'):
                cursor += 1
            if cursor not in matching or items[cursor][0] != '(':
                continue
            for token, position in items[cursor + 1:matching[cursor]]:
                if token in aliases:
                    line = text.count('\n', 0, position) + 1
                    errors.append(f'{source.relative_to(root)}:{line}: Inject the owning component instead of {token}. Read component.state inside the consumer.')
    errors.extend(check_dependency_parameters(root, sources))
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Koin uses constructor references and component dependencies.')
