import argparse
import re
import sys

from source_scope import parse_scope, source_files

from configuration import load

from check_composition import MODIFIERS, skip_annotation
from check_viewmodels import qualified, resolve, source_model


INTRINSICS = {'require', 'requireNotNull', 'check', 'checkNotNull', 'error', 'runCatching'}
EXCEPTIONAL = {'getOrThrow', 'completeExceptionally', 'resumeWithException', 'tryResumeWithException'}
NATIVE = {
    'java.io.OutputStream': {'write': {'IOException'}, 'flush': {'IOException'}, 'close': {'IOException'}},
    'java.io.InputStream': {'read': {'IOException'}, 'close': {'IOException'}},
    'javax.net.SocketFactory': {'createSocket': {'IOException'}},
    'javax.net.ssl.SSLSocketFactory': {'createSocket': {'IOException'}},
    'java.nio.file.SimpleFileVisitor': {'postVisitDirectory': {'IOException'}, 'visitFileFailed': {'IOException'}},
    'kotlinx.serialization.json.JsonTransformingSerializer': {'transformDeserialize': {'SerializationException'}},
    'android.content.ContentProvider': {
        'call': {'SecurityException'},
        'query': {'UnsupportedOperationException'},
        'insert': {'UnsupportedOperationException'},
        'delete': {'UnsupportedOperationException'},
        'update': {'UnsupportedOperationException'},
    },
}
EXCEPTION_BASES = {'Throwable', 'Exception', 'RuntimeException', 'Error', 'IOException', 'CancellationException', 'AssertionError', 'LinkageError', 'VirtualMachineError', 'OutOfMemoryError', 'StackOverflowError', 'NotImplementedError'}
NATIVE_EXCEPTIONS = {
    'IOException': {'java.io.IOException'},
    'SerializationException': {'kotlinx.serialization.SerializationException'},
    'SecurityException': {'kotlin.SecurityException', 'java.lang.SecurityException'},
    'UnsupportedOperationException': {'kotlin.UnsupportedOperationException', 'java.lang.UnsupportedOperationException'},
}
SIGNATURES = {
    'write': {('kotlin.Int',), ('kotlin.ByteArray',), ('kotlin.ByteArray', 'kotlin.Int', 'kotlin.Int')},
    'read': {(), ('kotlin.ByteArray',), ('kotlin.ByteArray', 'kotlin.Int', 'kotlin.Int')},
    'flush': {()},
    'close': {()},
    'postVisitDirectory': {('java.nio.file.Path', 'java.io.IOException')},
    'visitFileFailed': {('java.nio.file.Path', 'java.io.IOException')},
    'transformDeserialize': {('kotlinx.serialization.json.JsonElement',)},
    'call': {('kotlin.String', 'kotlin.String', 'android.os.Bundle'), ('kotlin.String', 'kotlin.String', 'kotlin.String', 'android.os.Bundle')},
    'query': {('android.net.Uri', 'kotlin.Array', 'kotlin.String', 'kotlin.Array', 'kotlin.String')},
    'insert': {('android.net.Uri', 'android.content.ContentValues')},
    'delete': {('android.net.Uri', 'kotlin.String', 'kotlin.Array')},
    'update': {('android.net.Uri', 'android.content.ContentValues', 'kotlin.String', 'kotlin.Array')},
    'createSocket': {(), ('kotlin.String', 'kotlin.Int'), ('java.net.InetAddress', 'kotlin.Int'), ('kotlin.String', 'kotlin.Int', 'java.net.InetAddress', 'kotlin.Int'), ('java.net.InetAddress', 'kotlin.Int', 'java.net.InetAddress', 'kotlin.Int'), ('java.net.Socket', 'kotlin.String', 'kotlin.Int', 'kotlin.Boolean')},
}
SYMBOLS = set(NATIVE) | {
    'java.io.IOException',
    'kotlinx.serialization.SerializationException',
    'kotlin.coroutines.cancellation.CancellationException',
    'kotlinx.coroutines.CancellationException',
    'kotlinx.coroutines.CoroutineExceptionHandler',
    'java.util.concurrent.CancellationException',
}
SYMBOLS.update(kind for signatures in SIGNATURES.values() for signature in signatures for kind in signature)
MESSAGE = 'Return Result.Success or Result.Failure and handle the result. Exceptions may cross only native API adapters; coroutine cancellation remains cancellation.'


def canonical(name, package, imports):
    if name in {'Throwable', 'Exception', 'RuntimeException', 'Error', 'IllegalArgumentException', 'IllegalStateException', 'UnsupportedOperationException', 'SecurityException', 'Int', 'String', 'ByteArray', 'Array', 'Boolean'} and name not in imports:
        return 'kotlin.' + name
    return resolve(name, package, imports)


def cancellation(name):
    return name in {
        'kotlin.coroutines.cancellation.CancellationException',
        'kotlinx.coroutines.CancellationException',
        'java.util.concurrent.CancellationException',
    }


def classes(items, matching, package, imports):
    found = []
    for index, (value, _) in enumerate(items):
        if value not in {'class', 'object'} or index and items[index - 1][0] == ':':
            continue
        cursor = index + 1
        name = None
        if cursor < len(items) and re.fullmatch(r'\w+|`[^`]+`', items[cursor][0]):
            name = items[cursor][0].strip('`')
            cursor += 1
        while cursor < len(items) and items[cursor][0] not in {':', '{', '}', ';', 'fun', 'class', 'object', 'val', 'var'}:
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        bases = []
        if cursor < len(items) and items[cursor][0] == ':':
            base, end = qualified(items, cursor + 1)
            bases.append(canonical(base, package, imports))
            cursor = end
        while cursor < len(items) and items[cursor][0] not in {'{', '}', ';', 'fun', 'class', 'object', 'val', 'var'}:
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        if cursor in matching and items[cursor][0] == '{':
            found.append((index, cursor, matching[cursor], name, bases))
        elif bases:
            found.append((index, cursor, cursor, name, bases))
    return found


def function_scopes(items, matching):
    found = []
    for index, (value, _) in enumerate(items):
        if value != 'fun':
            continue
        opening = index + 1
        while opening < len(items) and items[opening][0] not in {'(', '{', '=', ';'}:
            opening += 1
        if opening not in matching or items[opening][0] != '(':
            continue
        name = items[opening - 1][0].strip('`')
        closing = matching[opening]
        body = closing + 1
        while body < len(items) and items[body][0] not in {'{', '=', '}', ';', 'fun', 'class', 'object'}:
            body = matching[body] + 1 if body in matching else body + 1
        if body >= len(items) or items[body][0] not in {'{', '='}:
            continue
        if items[body][0] == '{':
            end = matching.get(body, body)
        else:
            end = body + 1
            while end < len(items) and items[end][0] not in {'}', ';', 'fun', 'class', 'object', 'val', 'var'}:
                end = matching[end] + 1 if end in matching else end + 1
        prefix = index - 1
        override = False
        while prefix >= 0 and items[prefix][0] in MODIFIERS:
            override |= items[prefix][0] == 'override'
            prefix -= 1
        parameters = {}
        for position in range(opening + 1, closing - 1):
            if items[position + 1][0] == ':':
                parameters[items[position][0]] = qualified(items, position + 2)[0]
        found.append((index, opening, closing, body, end, name, override, parameters))
    return found


def catches(items, matching, package, imports):
    found = []
    for index, (value, _) in enumerate(items):
        if value != 'catch' or index + 1 not in matching:
            continue
        opening = index + 1
        closing = matching[opening]
        body = closing + 1
        if body not in matching or opening + 3 >= closing:
            continue
        name = items[opening + 1][0]
        kind, _ = qualified(items, opening + 3)
        found.append((body, matching[body], name, canonical(kind, package, imports)))
    return found


def annotations(items):
    found = []
    for index, (value, _) in enumerate(items):
        if value != '@':
            continue
        end = skip_annotation(items, index)
        name, _ = qualified(items, index + 1)
        if index + 2 < len(items) and items[index + 2][0] == ':':
            name, _ = qualified(items, index + 3)
        found.append((index, end, name))
    return found


def check(root, *, module=None):
    config = load(root, 'resultType', 'atomicWriter', module=module)
    module_configs = {
        name: load(root, 'resultType', 'atomicWriter', module=name)
        for name in config.get('modules', {})
    } if module is None else {}
    errors = []
    sources = source_files(root, module, include_tests=False)
    for path in sources:
        path_config = module_configs.get(path.relative_to(root).parts[0], config)
        result = path_config['resultType']
        writer_package, writer_name = path_config['atomicWriter'].rsplit('.', 1)
        symbols = SYMBOLS | {result}
        text, items, matching, package, imports, ignored = source_model(path)
        for index, (value, _) in enumerate(items):
            if value == 'typealias' and index + 2 < len(items):
                cursor = index + 2
                if items[cursor][0] == '<':
                    depth = 1
                    cursor += 1
                    while cursor < len(items) and depth:
                        depth += (items[cursor][0] == '<') - (items[cursor][0] == '>')
                        cursor += 1
                if cursor < len(items) and items[cursor][0] == '=':
                    imports[items[index + 1][0]] = qualified(items, cursor + 1)[0]
        for start, end in ignored:
            wildcard = re.search(r'\bimport\s+([\w.]+)\.\*', text[start:end])
            if wildcard:
                for symbol in symbols:
                    namespace, short = symbol.rsplit('.', 1)
                    if namespace == wildcard[1]:
                        imports.setdefault(short, symbol)
        types = classes(items, matching, package, imports)
        functions = function_scopes(items, matching)
        handlers = catches(items, matching, package, imports)
        local_result = any(entry[3] == 'Result' for entry in types)

        def report(index, message=MESSAGE):
            line = text.count('\n', 0, items[index][1]) + 1
            errors.append(f'{path.relative_to(root)}:{line}: {message}')

        def owner(index):
            candidates = [function for function in functions if function[3] <= index < function[4]]
            return max(candidates, default=None, key=lambda function: function[0])

        top_level = [function for function in functions
                     if not any(start < function[0] < stop for _, start, stop, _, _ in types)
                     and not any(other[3] < function[0] < other[4] for other in functions)]
        atomic_functions = [function for function in top_level if package == writer_package
                            and canonical(qualified(items, function[0] + 1)[0], package, imports) == 'android.util.AtomicFile.' + function[5]]
        atomic_owners = {function[0] for function in atomic_functions if function[5] == writer_name}
        helpers = []
        for function in atomic_functions:
            prefix = function[0] - 1
            modifiers = set()
            while prefix >= 0 and items[prefix][0] in MODIFIERS:
                modifiers.add(items[prefix][0])
                prefix -= 1
            if ('private' not in modifiers or sum(other[5] == function[5] for other in functions) != 1
                    or any(function[5] in other[7] for other in functions)
                    or any(value in {'val', 'var'} and items[position + 1][0] == function[5]
                           for position, (value, _) in enumerate(items[:-1]))):
                continue
            callers = set()
            for position, (value, _) in enumerate(items):
                if value != function[5] or any(position == other[1] - 1 for other in functions):
                    continue
                call = position + 1 < len(items) and items[position + 1][0] in {'(', '{', '<'}
                reference = position >= 2 and items[position - 1][0] == ':' and items[position - 2][0] == ':'
                if call or reference:
                    caller = owner(position)
                    callers.add(caller[0] if caller and not reference else None)
            helpers.append((function[0], callers))
        while True:
            owned = {position for position, callers in helpers if callers and callers <= atomic_owners}
            if owned <= atomic_owners:
                break
            atomic_owners.update(owned)

        def guarded(index, predicate, lower_bound=0):
            for position in range(lower_bound, index):
                if items[position][0] != 'if' or position + 1 not in matching:
                    continue
                opening = position + 1
                closing = matching[opening]
                body = closing + 1
                if body == index or body in matching and items[body][0] == '{' and body < index < matching[body]:
                    if predicate(opening + 1, closing):
                        return True
            return False

        def fatal_condition(start, end, variable):
            while start < end and items[start][0] == '(' and matching.get(start) == end - 1:
                start, end = start + 1, end - 1
            position = start
            splits = []
            while position < end:
                value = items[position][0]
                if value == '|':
                    return False
                if value == '&' and position + 1 < end and items[position + 1][0] == '&':
                    splits.append(position)
                    position += 2
                else:
                    position = matching[position] + 1 if position in matching else position + 1
            if splits:
                return any(fatal_condition(left, right, variable) for left, right in zip([start] + [split + 2 for split in splits], splits + [end]))
            if end - start < 4 or [value for value, _ in items[start:start + 3]] != [variable, '!', 'is']:
                return False
            kind, stop = qualified(items, start + 3)
            return stop == end and canonical(kind, package, imports) in {'kotlin.Exception', 'java.lang.Exception'}

        def native_errors(index):
            method = owner(index)
            if method is None or not method[6]:
                return set()
            signature = tuple(canonical(kind, package, imports) for kind in method[7].values())
            if signature not in SIGNATURES.get(method[5], set()):
                return set()
            containers = [entry for entry in types if entry[1] < method[0] < entry[2]]
            if not containers:
                return set()
            container = max(containers, key=lambda entry: entry[1])
            allowed = set().union(*(NATIVE.get(base, {}).get(method[5], set()) for base in container[4]))
            if 'SecurityException' in allowed and not guarded(index, lambda start, end: any(canonical(qualified(items, position)[0], package, imports) == 'android.os.Binder.getCallingUid' for position in range(start, end))):
                allowed.remove('SecurityException')
            return allowed

        for start, _, _, _, bases in types:
            if any(base.rsplit('.', 1)[-1] in EXCEPTION_BASES or base.endswith('Exception') for base in bases):
                report(start, 'Use a data error in Result.Failure instead of defining an exception class.')
        for start, end, name in annotations(items):
            name = imports.get(name, name)
            raw = text[items[start][1]:items[end - 1][1] + len(items[end - 1][0])]
            if name in {'Suppress', 'kotlin.Suppress', 'SuppressWarnings', 'java.lang.SuppressWarnings'} and re.search(r'RETURN_VALUE_NOT_USED|return.value|CheckResult|["\'](?:all|warnings)["\']', raw, re.I):
                report(start, 'Handle Result.Failure instead of suppressing the unused-result compiler check.')
            if name not in {'IgnorableReturnValue', 'kotlin.IgnorableReturnValue'}:
                continue
            following = [function for function in functions if function[0] >= end and not any(items[index][0] in {'{', '}', ';', '='} for index in range(end, function[0]))]
            if not following:
                continue
            function = min(following, key=lambda entry: entry[0])
            header = items[function[2] + 1:function[3]]
            result_type = any(canonical(qualified(header, index)[0], package, imports) in {result, result + '.Success', result + '.Failure'} for index in range(len(header)))
            explicit = bool(header and header[0][0] == ':')
            if result_type or not explicit:
                report(start, 'Result-producing functions cannot be ignorable. Declare an explicit non-Result return type only for optional native handles.')
        index = 0
        while index < len(items):
            value, offset = items[index]
            if any(start <= offset < end for start, end in ignored):
                index += 1
                continue
            name, end = qualified(items, index)
            resolved = canonical(name, package, imports)
            if name.split('.')[0] == 'Result' and 'Result' not in imports and not (result.rsplit('.', 1)[-1] == 'Result' and package == result.rsplit('.', 1)[0]) and not local_result:
                resolved = 'kotlin.' + name
            leaf = resolved.rsplit('.', 1)[-1]
            call = end < len(items) and items[end][0] in {'(', '{', '<'}
            reference = index >= 2 and items[index - 1][0] == ':' and items[index - 2][0] == ':'
            if resolved == 'kotlin.Result' or resolved.startswith('kotlin.Result.'):
                report(index, f'Use {result} with Success and Failure instead of kotlin.Result.')
            if resolved == 'kotlinx.coroutines.CoroutineExceptionHandler' or resolved.startswith('kotlinx.coroutines.CoroutineExceptionHandler.'):
                report(index, f'Return {result} instead of using CoroutineExceptionHandler.')
            if (call or reference) and ((name in INTRINSICS and (index == 0 or items[index - 1][0] != '.')) or resolved in {'kotlin.' + intrinsic for intrinsic in INTRINSICS} or leaf in EXCEPTIONAL):
                report(index)
            if (call or reference) and leaf in {'startWrite', 'finishWrite', 'failWrite'}:
                method = owner(index)
                if method is None or method[0] not in atomic_owners:
                    report(index, f'Use {path_config["atomicWriter"]} so one owner commits or rolls back each AtomicFile write.')
            if call and leaf == 'close' and end + 1 < len(items) and items[end][0] == '(':
                argument = end + 1
                thrown, _ = qualified(items, argument)
                caught = any(start < index < stop and thrown == variable for start, stop, variable, _ in handlers)
                method = owner(index)
                parameter = canonical(method[7].get(thrown, ''), package, imports) if method else ''
                if canonical(thrown, package, imports).endswith(('Exception', 'Throwable', 'Error')) or parameter.endswith(('Exception', 'Throwable', 'Error')) or caught:
                    report(index, 'Send Result.Failure through the channel instead of closing a flow with an exception.')
            if value == 'throw' and index + 1 < len(items):
                target, _ = qualified(items, index + 1)
                kind = canonical(target, package, imports)
                caught_handler = max((handler for handler in handlers if handler[0] < index < handler[1] and handler[2] == target), default=None, key=lambda handler: handler[0])
                caught = [caught_handler[3]] if caught_handler else []
                if cancellation(kind) or any(cancellation(kind) for kind in caught):
                    index = end
                    continue
                if any(kind in {'kotlin.Error', 'java.lang.Error'} for kind in caught) or any(kind in {'kotlin.Throwable', 'java.lang.Throwable'} for kind in caught) and guarded(index, lambda start, end: fatal_condition(start, end, target), caught_handler[0]):
                    index = end
                    continue
                allowed = native_errors(index)
                method = owner(index)
                parameter = canonical(method[7].get(target, ''), package, imports) if method else ''
                permitted = set().union(*(NATIVE_EXCEPTIONS.get(kind, set()) for kind in allowed))
                if kind not in permitted and parameter not in permitted and not any(kind in permitted for kind in caught):
                    report(index)
            index = end
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Application failures use Result values; cancellation and native exception contracts remain bounded.')
