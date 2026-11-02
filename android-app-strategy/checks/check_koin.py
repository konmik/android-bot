import argparse
from pathlib import Path

from check_composition import tokens
from check_dependency_injection import pairs
import re
import sys


def check(root):
    errors = []
    ignored = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
    calls = re.compile(r'(?<![\w.])(?:(?:this(?:@\w+)?|org\.koin[\w.]*)\.)?(?:single|singleOf|factory|factoryOf|scoped|scopedOf|viewModel|viewModelOf)\s*(?=[<({])')
    reference = re.compile(r'(?:singleOf|viewModelOf)\s*\(\s*::[A-Za-z_]\w*\s*\)')
    for source in sorted(root.glob('*/src/**/*.kt')):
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
            if matched and not code[matched.end():].lstrip().startswith('{'):
                continue
            line = code.count('\n', 0, call.start()) + 1
            errors.append(f'{source.relative_to(root)}:{line}: Use viewModelOf(::ViewModel) or singleOf(::Type). Inject components directly through constructors; use a named construction function for platform setup.')
        for alias in re.finditer(r'import\s+org\.koin\.[\w.]*\.(?:single|singleOf|factory|factoryOf|scoped|scopedOf|viewModel|viewModelOf)\s+as\s+\w+', code):
            line = code.count('\n', 0, alias.start()) + 1
            errors.append(f'{source.relative_to(root)}:{line}: Use Koin imports without aliases so registration references remain visible.')
    flow_aliases = {'StateFlow', 'MutableStateFlow'}
    declarations = []
    for source in sorted(root.glob('*/src/**/*.kt')):
        if source.relative_to(root).parts[2].lower().startswith(('test', 'androidtest')):
            continue
        code = ignored.sub(lambda match: re.sub(r'[^\n]', ' ', match[0]), source.read_text(encoding='utf-8'))
        flow_aliases.update(match[1] for match in re.finditer(r'import\s+kotlinx\.coroutines\.flow\.(?:Mutable)?StateFlow\s+as\s+(\w+)', code))
        declarations.extend(re.findall(r'\btypealias\s+(\w+)(?:\s*<[^>]+>)?\s*=\s*([^\n]+)', code))
    for _ in range(len(declarations)):
        flow_aliases.update(name for name, target in declarations if any(re.search(r'\b' + re.escape(alias) + r'\b', target) for alias in flow_aliases.copy()))
    for source in sorted(root.glob('*/src/**/*.kt')):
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
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path.cwd())
    errors = check(parser.parse_args().root)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Koin uses constructor references and component dependencies.')
