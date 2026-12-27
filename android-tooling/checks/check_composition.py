import argparse
import re
import sys

from source_scope import parse_scope, source_files


TOKENS = re.compile(r'//[^\n]*|/\*|\$*"""|\$*"|\'(?:\\.|[^\'\\])*\'|`[^`]*`|\w+|[^\s]')
GROOVY_TOKENS = re.compile(r"'''|\$/|\+\+|--|" + TOKENS.pattern)
COMMENT_DELIM = re.compile(r'/\*|\*/')
IDENT_RE = re.compile(r'\w+|`[^`]+`')
STRING_SCAN_CACHE = {}


def _string_scanner(delimiter, interpolation, quoted_escape, slashy, dollar_slashy, templates):
    key = (delimiter, interpolation, quoted_escape, slashy, dollar_slashy, templates)
    pattern = STRING_SCAN_CACHE.get(key)
    if pattern is None:
        parts = []
        if quoted_escape:
            parts.append(r'\\.')
        if slashy:
            parts.append(r'\\/')
        if dollar_slashy:
            parts.append(r'\$\$|\$/')
        parts.append(re.escape(delimiter))
        if templates and delimiter != "'''":
            parts.append(re.escape(interpolation))
        pattern = re.compile('|'.join(parts), re.DOTALL)
        STRING_SCAN_CACHE[key] = pattern
    return pattern
GROOVY_SLASHY_PREFIXES = frozenset({None, '(', '[', '{', ',', ':', ';', '.', '=', '?', '~', '+', '!', '>', '<', '&', '|', 'assert', 'case', 'in', 'return'})
MODIFIERS = set('abstract actual annotation companion const crossinline data enum expect external final infix inline inner internal lateinit noinline open operator out override private protected public reified sealed static strictfp suspend tailrec transient value vararg volatile'.split())


def tokens(text, templates=True, literal_tokens=False, groovy=False, nested_comments=True):
    pattern = GROOVY_TOKENS if groovy else TOKENS

    def scan(position, expression=False):
        braces = 0
        previous = None
        while match := pattern.search(text, position):
            value = match[0]
            position = match.end()
            if value == '/*':
                if not nested_comments:
                    end = text.find('*/', position)
                    position = len(text) if end < 0 else end + 2
                    continue
                depth = 1
                while depth and position < len(text):
                    nested = COMMENT_DELIM.search(text, position)
                    if nested is None:
                        position = len(text)
                        break
                    depth += 1 if nested[0] == '/*' else -1
                    position = nested.end()
                continue
            slashy = groovy and value == '/' and previous in GROOVY_SLASHY_PREFIXES
            if value.endswith('"') or value in {"'''", '$/'} or slashy:
                if literal_tokens:
                    yield '"', match.start()
                delimiter = '/$' if value == '$/' else value.lstrip('$')
                interpolation = '$' * (len(value) - len(delimiter) or 1) + '{'
                quoted_escape = delimiter == '"' or groovy and delimiter in {'"""', "'''"}
                dollar_slashy = value == '$/'
                scanner = _string_scanner(delimiter, interpolation, quoted_escape, slashy, dollar_slashy, templates)
                while position < len(text):
                    hit = scanner.search(text, position)
                    if hit is None:
                        position = len(text)
                        break
                    token = hit[0]
                    if token == delimiter:
                        position = hit.end()
                        break
                    if templates and delimiter != "'''" and token == interpolation:
                        yield '{', hit.start()
                        position = yield from scan(hit.end(), expression=True)
                        yield '}', position - 1
                    else:
                        position = hit.end()
                previous = '"'
                continue
            if value.startswith('//'):
                continue
            if value.startswith("'"):
                if literal_tokens:
                    yield "'", match.start()
                previous = "'"
                continue
            if expression:
                if value == '}' and braces == 0:
                    return position
                if value == '{':
                    braces += 1
                elif value == '}':
                    braces -= 1
            previous = value
            yield value, match.start()
        return len(text)

    yield from scan(0)


def skip_annotation(items, index):
    index += 1
    if index < len(items) and re.fullmatch(r'\w+|`[^`]+`', items[index][0]):
        index += 1
        while index + 1 < len(items) and items[index][0] in ('.', ':'):
            index += 2
    if index < len(items) and items[index][0] in ('(', '['):
        depth = 0
        while index < len(items):
            value = items[index][0]
            if value in ('(', '[', '{'):
                depth += 1
            elif value in (')', ']', '}'):
                depth -= 1
            index += 1
            if depth == 0:
                break
    return index


def check(root, *, module=None):
    errors = []
    sources = source_files(root, module) + source_files(root, module, 'java')
    for source in sources:
        text = source.read_text(encoding='utf-8')
        items = list(tokens(text, templates=source.suffix == '.kt'))
        modifiers = set()
        index = 0
        while index < len(items):
            value, offset = items[index]
            if value == '@':
                index = skip_annotation(items, index)
                continue
            if value == 'non' and index + 2 < len(items) and items[index + 1][0] == '-' and items[index + 2][0] == 'sealed':
                modifiers.add('open')
                index += 3
                continue
            if value in MODIFIERS:
                modifiers.add(value)
            else:
                if value == 'class':
                    forbidden = 'open' in modifiers or 'abstract' in modifiers and 'sealed' not in modifiers
                    java_class = source.suffix == '.java' and (index == 0 or items[index - 1][0] != '.')
                    if forbidden or java_class and not modifiers & {'final', 'sealed'}:
                        line = text.count('\n', 0, offset) + 1
                        errors.append(f'{source.relative_to(root)}:{line}: Keep project classes final or sealed and use composition or interfaces instead of open class inheritance. Remove open or non-sealed abstract classes; use final or sealed for Java classes.')
                modifiers.clear()
            index += 1
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Project classes are final or sealed and use composition or interfaces.')
