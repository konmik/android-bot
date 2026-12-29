import argparse
from pathlib import Path
import sys

from source_scope import parse_scope, source_files

from check_composition import tokens
from check_fqn import IDENTIFIER, headers


DEFERRED_TYPES = {'CompletableDeferred', 'Deferred'}
COROUTINE_ASYNC = {'kotlinx.coroutines.async', 'kotlinx.coroutines.BuildersKt.async'}
DISPATCHERS = 'kotlinx.coroutines.Dispatchers'
JSON_FACTORIES = {'kotlinx.serialization.json.Json', 'kotlinx.serialization.json.JsonKt.Json'}
JSON_TREE_NAMES = {
    'JsonElement', 'JsonObject', 'JsonArray', 'JsonPrimitive', 'JsonNull', 'JsonUnquotedLiteral',
    'JsonObjectBuilder', 'JsonArrayBuilder', 'JsonTransformingSerializer', 'JsonContentPolymorphicSerializer',
    'buildJsonObject', 'buildJsonArray', 'jsonObject', 'jsonArray', 'jsonPrimitive',
    'parseToJsonElement', 'decodeFromJsonElement', 'encodeToJsonElement', 'decodeJsonElement', 'encodeJsonElement',
}
DEFERRED_MESSAGE = 'Use suspend operations and StateFlow instead of Deferred.'
DISPATCHERS_MESSAGE = 'Inject AppDispatchers and use its io dispatcher.'
APP_DISPATCHERS_INSTANTIATION_MESSAGE = 'Inject AppDispatchers through Koin instead of instantiating it in place.'
JSON_MESSAGE = 'Use the shared appJson instance.'
JSON_TREE_MESSAGE = 'Serialize JSON with @Serializable data classes instead of raw JSON trees.'


def qualified_start(values, index):
    while index >= 2 and values[index - 1] == '.' and IDENTIFIER.fullmatch(values[index - 2]):
        index -= 2
    return index


def json_construction(values, start, end):
    if values[max(0, start - 2):start] == [':', ':']:
        return True
    if start and values[start - 1] in {':', 'as', 'is'}:
        return False
    if values[end:end + 2] == ['.', 'Companion']:
        end += 2
    if values[end:end + 3] == [':', ':', 'invoke']:
        return True
    if values[end:end + 2] == ['.', 'invoke']:
        end += 2
    return end < len(values) and values[end] in {'(', '{'}


def violations(text, kotlin, shared_initializer, dispatcher_owner, is_di_module=False):
    items = list(tokens(text, templates=kotlin, nested_comments=kotlin))
    values = [value.strip('`') for value, _ in items]
    package, imports, headers_indices, _ = headers(items)
    wildcard = any(
        values[index:index + 6] == ['import', 'kotlinx', '.', 'coroutines', '.', '*']
        for index in headers_indices
    )
    async_names = {alias for alias, name in imports.items() if name in COROUTINE_ASYNC}
    if (wildcard or package == 'kotlinx.coroutines') and 'async' not in imports:
        async_names.add('async')

    dispatcher_names = {alias for alias, name in imports.items() if name == DISPATCHERS}
    if (wildcard or package == 'kotlinx.coroutines') and 'Dispatchers' not in imports:
        dispatcher_names.add('Dispatchers')

    json_names = {alias for alias, name in imports.items() if name in JSON_FACTORIES}
    if 'Json' not in imports:
        json_names.add('Json')

    for index, (token, offset) in enumerate(items):
        name = token.strip('`')
        if not is_di_module and name == 'AppDispatchers' and index not in headers_indices:
            prev = values[index - 1] if index > 0 else ''
            nxt = values[index + 1] if index + 1 < len(values) else ''
            if nxt == '(' and prev not in {'class', 'constructor', 'fun', '::'}:
                yield offset, APP_DISPATCHERS_INSTANTIATION_MESSAGE
        if not dispatcher_owner and name in {'IO', 'getIO'}:
            separator = index - 1
            if values[index - 2:index] in (['?', '.'], [':', ':']):
                separator -= 1
            if separator > 0 and values[separator:index] in (['.'], ['?', '.'], [':', ':']):
                start = qualified_start(values, separator - 1)
                receiver = ''.join(values[start:separator])
                if receiver == DISPATCHERS or receiver in dispatcher_names:
                    yield offset, DISPATCHERS_MESSAGE
        if name in DEFERRED_TYPES:
            yield offset, DEFERRED_MESSAGE
        elif name in JSON_TREE_NAMES:
            yield offset, JSON_TREE_MESSAGE
        elif name in {'async', 'Json'} or name in async_names or name in json_names:
            start = qualified_start(values, index)
            qualified = ''.join(values[start:index + 1])
            if qualified in COROUTINE_ASYNC or (name in async_names and index not in headers_indices):
                yield offset, DEFERRED_MESSAGE
            elif index not in headers_indices and (
                qualified in JSON_FACTORIES or (start == index and name in json_names)
            ) and json_construction(values, start, index + 1):
                if shared_initializer and values[index - 3:index] == ['val', 'appJson', '=']:
                    shared_initializer = False
                    continue
                yield offset, JSON_MESSAGE


def check(root, *, module=None):
    files = sorted(
        source_files(root, module, suffix='kt', include_tests=False)
        + source_files(root, module, suffix='java', include_tests=False)
    )
    errors = []
    for path in files:
        relative = path.relative_to(root).as_posix()
        text = path.read_text(encoding='utf-8')
        kotlin = path.suffix.lower() != '.java'
        shared_initializer = path.name == 'AppJson.kt'
        dispatcher_owner = path.name == 'AppDispatchers.kt'
        is_di_module = path.parent.name == 'di' and path.name.endswith('Module.kt')
        for offset, message in violations(text, kotlin, shared_initializer, dispatcher_owner, is_di_module):
            line = text.count('\n', 0, offset) + 1
            column = offset - text.rfind('\n', 0, offset)
            errors.append(f'{relative}:{line}:{column}: {message}')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Component architecture source check passed.')
