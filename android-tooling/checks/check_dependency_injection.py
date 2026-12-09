import argparse
import re
import sys

from source_scope import parse_scope, source_files

from configuration import load

from check_composition import skip_annotation, tokens


SETUP = {
    'org.koin.android.ext.koin.androidContext',
    'org.koin.core.context.startKoin',
    'org.koin.compose.KoinApplicationPreview',
    'org.koin.dsl.module',
    'org.koin.core.module.dsl.singleOf',
    'org.koin.core.module.dsl.bind',
    'org.koin.core.module.dsl.factoryOf',
    'org.koin.core.module.dsl.viewModel',
    'org.koin.core.module.dsl.viewModelOf',
    'org.koin.core.parameter.parametersOf',
}
COMPOSE_ACCESS = {'koinViewModel'}
MESSAGE = 'Supply dependencies through constructor parameters. Compose may resolve ViewModels only in direct default parameter expressions; AndroidComponentFactory and module bindings own graph construction.'


def pairs(items):
    result = {}
    stack = []
    for index, (value, _) in enumerate(items):
        if value in ('(', '[', '{'):
            stack.append(index)
        elif value in (')', ']', '}') and stack:
            start = stack.pop()
            result[start] = index
    return result


def functions(items, matching, imports):
    annotations = set()
    index = 0
    while index < len(items):
        value = items[index][0]
        if value == '@':
            end = skip_annotation(items, index)
            name = ''.join(item[0] for item in items[index + 1:end]).split('(')[0]
            annotations.add(imports.get(name, name))
            index = end
            continue
        if value == 'fun':
            start = index + 1
            while start < len(items) and items[start][0] not in ('(', '{', '=', ';'):
                start += 1
            if start < len(items) and items[start][0] == '(' and start in matching:
                end = matching[start]
                yield items[start - 1][0], start, end, 'androidx.compose.runtime.Composable' in annotations
            annotations.clear()
        elif value in ('{', '}', ';', 'val', 'var', 'class', 'object', 'interface'):
            annotations.clear()
        index += 1


def default_spans(items, start, end, matching):
    index = start + 1
    expression = None
    angles = 0
    while index < end:
        value = items[index][0]
        if value in ('(', '[', '{') and index in matching:
            index = matching[index] + 1
            continue
        if value == '<':
            angles += 1
        elif value == '>' and angles:
            angles -= 1
        elif value == '=' and angles == 0 and expression is None:
            expression = index + 1
        elif value == ',' and angles == 0 and expression is not None:
            yield expression, index
            expression = None
        index += 1
    if expression is not None:
        yield expression, end


def direct_in_span(items, index, span):
    start, end = span
    return start <= index < end and sum(value == '{' for value, _ in items[start:index]) == sum(value == '}' for value, _ in items[start:index])


def direct_factory_lookup(items, index, span, close_to_open):
    start, end = span
    if not (start <= index < end):
        return False
    brace_stack = []
    for cursor in range(start, index):
        tok = items[cursor][0]
        if tok == '{':
            prev = items[cursor - 1][0] if cursor > start else ''
            open_paren = close_to_open.get(cursor - 1) if prev == ')' else None
            is_when = open_paren is not None and open_paren > 0 and items[open_paren - 1][0] == 'when'
            brace_stack.append(is_when)
        elif tok == '}' and brace_stack:
            brace_stack.pop()
    return all(brace_stack)


def activity_bodies(items, matching, imports):
    activities = {'androidx.activity.ComponentActivity', 'androidx.appcompat.app.AppCompatActivity', 'android.app.Activity'}
    for index, (value, _) in enumerate(items):
        if value != 'class':
            continue
        cursor = index + 2
        while cursor < len(items) and items[cursor][0] not in (':', '{', ';', 'class'):
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        if cursor >= len(items) or items[cursor][0] != ':':
            continue
        cursor += 1
        base = items[cursor][0]
        cursor += 1
        while cursor + 1 < len(items) and items[cursor][0] == '.':
            base += '.' + items[cursor + 1][0]
            cursor += 2
        if imports.get(base, base) not in activities:
            continue
        while cursor < len(items) and items[cursor][0] not in ('{', ';', 'class'):
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        if cursor in matching and items[cursor][0] == '{':
            yield cursor + 1, matching[cursor]


def check(root, *, module=None):
    config = load(root, 'componentFactory', module=module)
    module_configs = {
        name: load(root, 'componentFactory', module=name)
        for name in config.get('modules', {})
    } if module is None else {}
    sources = source_files(root, module, include_tests=False)
    classes = set()
    for source in sources:
        items = list(tokens(source.read_text(encoding='utf-8')))
        classes.update(items[index + 1][0] for index, item in enumerate(items[:-1]) if item[0] == 'class')
    errors = []
    for source in sources:
        path_config = module_configs.get(source.relative_to(root).parts[0], config)
        factory_package, factory_name = path_config['componentFactory'].rsplit('.', 1)
        text = source.read_text(encoding='utf-8')
        items = list(tokens(text))
        matching = pairs(items)
        masked = list(re.sub(r'[^\n]', ' ', text))
        for value, offset in items:
            masked[offset:offset + len(value)] = value
        code = ''.join(masked)
        imports = {}
        ignored = []
        for match in re.finditer(r'(?:^|(?<=;))\s*(?:import|package)\s+([\w.*]+)(?:\s+as\s+(\w+))?[^\S\n]*;?', code, re.M):
            ignored.append((match.start(), match.end()))
            if match[0].lstrip(';').lstrip().startswith('import'):
                imports[match[2] or match[1].rsplit('.', 1)[-1]] = match[1]
                if match[1].startswith('org.koin.') and match[1].endswith('.*'):
                    line = text.count('\n', 0, match.start()) + 1
                    errors.append(f'{source.relative_to(root)}:{line}: Use explicit Koin imports. {MESSAGE}')
        declarations = list(functions(items, matching, imports))
        activities = list(activity_bodies(items, matching, imports))
        defaults = [span for _, start, end, composable in declarations if composable for span in default_spans(items, start, end, matching)]
        roots = []
        factory_roots = []
        provider_roots = []
        close_to_open = {close_idx: open_idx for open_idx, close_idx in matching.items()}
        is_factory = source.stem == factory_name and re.search(r'^package\s+' + re.escape(factory_package) + r'\s*$', code, re.M) is not None and re.search(r'class\s+' + re.escape(factory_name) + r'\s*:\s*(?:android\.app\.)?AppComponentFactory\s*\(', code) is not None
        is_module = source.parent.name == 'di' and source.name.endswith('Module.kt')
        if is_factory:
            for name, _, end, _ in declarations:
                if not name.startswith('instantiate'):
                    continue
                body = end + 1
                while body < len(items) and items[body][0] not in ('=', '{', 'fun', 'class', ';'):
                    body += 1
                if body < len(items) and items[body][0] == '=':
                    expression = body + 1
                    body = expression
                    while body < len(items) and items[body][0] not in (';', 'fun', '}'):
                        if body in matching:
                            body = matching[body] + 1
                        else:
                            body += 1
                    roots.append((expression, body))
                    factory_roots.append((expression, body))
                elif body in matching and items[body][0] == '{':
                    roots.append((body + 1, matching[body]))
                    factory_roots.append((body + 1, matching[body]))
                if name == 'instantiateProvider' and roots:
                    provider_roots.append(roots[-1])
        for index, (value, _) in enumerate(items):
            if is_module and imports.get(value, value) == 'org.koin.dsl.module':
                end = index + 1
                if end in matching and items[end][0] == '(':
                    end = matching[end] + 1
                if end in matching and items[end][0] == '{':
                    roots.append((end + 1, matching[end]))
        graph = []
        for index, (value, _) in enumerate(items):
            if value in classes and index + 1 in matching and items[index + 1][0] == '(':
                if any(start <= index < end for start, end in roots):
                    arguments = (index + 2, matching[index + 1])
                    graph.append(arguments)
                    if any(start <= index < end for start, end in provider_roots):
                        graph.extend((cursor + 1, matching[cursor]) for cursor in range(*arguments)
                                     if items[cursor][0] == '{' and cursor in matching and direct_in_span(items, cursor, arguments))
        index = 0
        while index < len(items):
            value, offset = items[index]
            if any(start <= offset < end for start, end in ignored):
                index += 1
                continue
            name = imports.get(value.strip('`'), value.strip('`'))
            end = index + 1
            if value == 'org':
                while end + 1 < len(items) and items[end][0] == '.':
                    name += '.' + items[end + 1][0].strip('`')
                    end += 2
            if is_module and value in {'get', 'getOrNull', 'getAll', 'inject'} and any(start <= index < end for start, end in roots):
                name = 'org.koin.core.scope.Scope.' + value
            koin_access = name.startswith('org.koin.') and name not in SETUP
            if koin_access:
                compose = name.rsplit('.', 1)[-1] in COMPOSE_ACCESS and any(direct_in_span(items, index, span) for span in defaults)
                construction = any(direct_in_span(items, index, span) for span in graph)
                factory_lookup = any(direct_factory_lookup(items, index, span, close_to_open) for span in factory_roots)
                activity_model = name == 'org.koin.androidx.viewmodel.ext.android.viewModel' and index > 0 and items[index - 1][0] == 'by' and any(direct_in_span(items, index, span) for span in activities)
                if not compose and not construction and not factory_lookup and not activity_model:
                    line = text.count('\n', 0, offset) + 1
                    errors.append(f'{source.relative_to(root)}:{line}: {MESSAGE}')
            index = end
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Dependencies use constructor injection and Compose default parameters.')
