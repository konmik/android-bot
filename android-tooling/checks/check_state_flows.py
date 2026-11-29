import argparse
from dataclasses import dataclass, field
from pathlib import Path
import re
import sys

from source_scope import parse_scope, source_files

from configuration import load

from check_composition import MODIFIERS, skip_annotation, tokens
from check_dependency_injection import pairs
from check_fqn import headers


FLOW_TYPES = {'StateFlow', 'MutableStateFlow', 'Flow', 'SharedFlow', 'MutableSharedFlow', 'State', 'MutableState', 'LiveData', 'MutableLiveData'}
MUTABLE_COLLECTIONS = {'MutableCollection', 'MutableIterable', 'MutableList', 'MutableSet', 'MutableMap', 'MutableIterator', 'ArrayList', 'HashMap', 'HashSet', 'LinkedHashMap', 'LinkedHashSet', 'ArrayDeque', 'LinkedList', 'ConcurrentHashMap', 'ConcurrentLinkedQueue', 'AtomicLong', 'AtomicInteger', 'AtomicBoolean', 'AtomicReference'}
MUTABLE_BUILDERS = {'mutableListOf': 'MutableList', 'mutableSetOf': 'MutableSet', 'mutableMapOf': 'MutableMap', 'arrayListOf': 'ArrayList', 'hashMapOf': 'HashMap', 'hashSetOf': 'HashSet', 'linkedMapOf': 'LinkedHashMap', 'linkedSetOf': 'LinkedHashSet', 'arrayOf': 'Array', 'arrayOfNulls': 'Array', 'emptyArray': 'Array'}
MUTABLE_TYPES = MUTABLE_COLLECTIONS | {'Any', 'Array', 'ByteArray', 'CharArray', 'IntArray', 'LongArray', 'BooleanArray', 'FloatArray', 'DoubleArray', 'ShortArray', 'UByteArray', 'UShortArray', 'UIntArray', 'ULongArray', 'StringBuilder', 'Date', 'Calendar', 'Bitmap', 'Bundle', 'Intent'}
RUNTIME_HANDLES = FLOW_TYPES | {
    'Context', 'Activity', 'Service', 'ViewModel', 'SpeechRecognizer', 'Job', 'Deferred',
    'CompletableDeferred', 'CoroutineScope', 'Mutex', 'Channel', 'ReceiveChannel', 'SendChannel',
    'Continuation', 'Executor', 'ExecutorService', 'ScheduledExecutorService', 'Future', 'Thread',
    'Process', 'Socket', 'ServerSocket', 'FileDescriptor', 'ParcelFileDescriptor', 'RandomAccessFile',
    'Closeable', 'AutoCloseable', 'Handler', 'Image', 'ImageReader', 'Surface', 'VirtualDisplay',
    'Lock', 'ReentrantLock', 'ReadWriteLock', 'ReentrantReadWriteLock', 'FileLock', 'Semaphore',
    'CountDownLatch',
}
COLLECTION_COPIES = {'toList': 'List', 'toMap': 'Map', 'toSet': 'Set', 'toMutableList': 'MutableList', 'toMutableMap': 'MutableMap', 'toMutableSet': 'MutableSet', 'toTypedArray': 'Array'}
CALLBACK_TYPES = {'Runnable', 'Callable', 'Consumer', 'BiConsumer', 'Supplier', 'Predicate', 'BiPredicate', 'KCallable'}
SCALARS = {'String', 'Boolean', 'Byte', 'Char', 'Short', 'Int', 'Long', 'Float', 'Double', 'Unit', 'Nothing'}
MESSAGE = 'Publish application state through one read-only StateFlow; expose external events as Flow and keep gateway implementation state private.'
IDENTIFIER = re.compile(r'\w+|`[^`]+`')


@dataclass(frozen=True)
class Type:
    name: str
    arguments: tuple = ()


@dataclass
class Property:
    name: str
    index: int
    modifiers: set
    mutable: bool
    declared: Type | None
    expression: list
    getter: bool = False
    delegated: bool = False

    @property
    def public(self):
        return not self.modifiers & {'private', 'protected'}


@dataclass
class Declaration:
    source: object
    name: str
    index: int
    kind: str
    modifiers: set
    constructor: tuple | None
    body: tuple | None
    bases: list
    properties: dict = field(default_factory=dict)
    parameters: dict = field(default_factory=dict)
    methods: list = field(default_factory=list)

    @property
    def value(self):
        return bool(self.modifiers & {'data', 'sealed', 'enum', 'value'})


@dataclass
class Source:
    path: Path
    text: str
    items: list
    matching: dict
    package: str
    imports: dict
    declarations: list = field(default_factory=list)


def modifiers_before(items, index):
    found = set()
    cursor = index - 1
    while cursor >= 0 and items[cursor][0] in MODIFIERS:
        found.add(items[cursor][0])
        cursor -= 1
    return found


def parse_type(items, index):
    if index < len(items) and items[index][0] == 'suspend':
        candidate, end = parse_type(items, index + 1)
        if candidate and candidate.name == 'Function':
            return candidate, end
    if index < len(items) and items[index][0] == '(':
        depth = 1
        end = index + 1
        while end < len(items) and depth:
            depth += (items[end][0] == '(') - (items[end][0] == ')')
            end += 1
        if [value for value, _ in items[end:end + 2]] == ['-', '>']:
            _, end = parse_type(items, end + 2)
            return Type('Function'), end
        nested, closing = parse_type(items, index + 1)
        if nested and closing == end - 1:
            return nested, end + (end < len(items) and items[end][0] == '?')
        return None, index
    if index >= len(items) or not IDENTIFIER.fullmatch(items[index][0]):
        return None, index
    parts = [items[index][0].strip('`')]
    index += 1
    while index + 1 < len(items) and items[index][0] == '.' and IDENTIFIER.fullmatch(items[index + 1][0]):
        parts.append(items[index + 1][0].strip('`'))
        index += 2
    arguments = []
    if index < len(items) and items[index][0] == '<':
        index += 1
        while index < len(items) and items[index][0] != '>':
            if items[index][0] in ('in', 'out', '*', ','):
                index += 1
                continue
            argument, end = parse_type(items, index)
            if end == index:
                break
            arguments.append(argument)
            index = end
        if index < len(items) and items[index][0] == '>':
            index += 1
    if index < len(items) and items[index][0] == '?':
        index += 1
    if index + 1 < len(items) and items[index][0] == '.' and items[index + 1][0] == '(':
        candidate, end = parse_type(items, index + 1)
        if candidate and candidate.name == 'Function':
            return candidate, end
    return Type('.'.join(parts), tuple(arguments)), index


def declaration_end(source, index):
    items = source.items
    cursor = index + 1
    while cursor < len(items):
        value = items[cursor][0]
        if value in (';', '}'):
            break
        if value in ('val', 'var', 'fun', 'class', 'interface', 'object', 'init', 'constructor'):
            break
        if value in MODIFIERS or value == '@':
            previous = items[cursor - 1][1] + len(items[cursor - 1][0])
            if '\n' in source.text[previous:items[cursor][1]]:
                break
        if cursor in source.matching:
            cursor = source.matching[cursor] + 1
        else:
            cursor += 1
    return cursor


def read_declarations(source):
    items = source.items
    for index, (kind, _) in enumerate(items[:-1]):
        if kind not in ('class', 'object', 'interface') or index and items[index - 1][0] in ('.', ':'):
            continue
        if not IDENTIFIER.fullmatch(items[index + 1][0]) and not (kind == 'object' and index and items[index - 1][0] == 'companion'):
            continue
        anonymous_companion = kind == 'object' and items[index + 1][0] in ('{', ':')
        name = 'Companion' if anonymous_companion else items[index + 1][0].strip('`')
        cursor = index + 1 if anonymous_companion else index + 2
        constructor = None
        if cursor < len(items) and items[cursor][0] == '<':
            depth = 1
            cursor += 1
            while cursor < len(items) and depth:
                depth += (items[cursor][0] == '<') - (items[cursor][0] == '>')
                cursor += 1
        while cursor < len(items) and items[cursor][0] in ('constructor', 'private', 'public', 'protected', 'internal'):
            cursor += 1
        if cursor in source.matching and items[cursor][0] == '(':
            constructor = cursor, source.matching[cursor]
            cursor = constructor[1] + 1
        bases = []
        if cursor < len(items) and items[cursor][0] == ':':
            cursor += 1
            while cursor < len(items):
                base, end = parse_type(items, cursor)
                if not base:
                    break
                bases.append(base)
                cursor = end
                if cursor in source.matching and items[cursor][0] == '(':
                    cursor = source.matching[cursor] + 1
                if cursor >= len(items) or items[cursor][0] != ',':
                    break
                cursor += 1
        if cursor < len(items) and items[cursor][0] == 'where':
            cursor += 1
            while cursor + 2 < len(items) and IDENTIFIER.fullmatch(items[cursor][0]) and items[cursor + 1][0] == ':':
                bound, end = parse_type(items, cursor + 2)
                if not bound:
                    break
                cursor = end
                if cursor >= len(items) or items[cursor][0] != ',':
                    break
                cursor += 1
        body = (cursor, source.matching[cursor]) if cursor in source.matching and items[cursor][0] == '{' else None
        parents = [owner.name.rsplit('.', 1)[-1] for owner in source.declarations if owner.body and owner.body[0] < index < owner.body[1]]
        full_name = '.'.join(filter(None, [source.package] + parents + [name]))
        modifiers = modifiers_before(items, index)
        if index and items[index - 1][0] == 'fun':
            modifiers.add('fun')
        source.declarations.append(Declaration(source, full_name, index, kind, modifiers, constructor, body, bases))


def constructor_initializer(source, start, stop):
    items = source.items
    if start >= stop or items[start][0] != '=':
        return []
    cursor = start + 1
    while cursor < stop:
        if items[cursor][0] == ',':
            next_parameter = cursor + 1
            while next_parameter < stop and (items[next_parameter][0] in MODIFIERS or items[next_parameter][0] == '@'):
                next_parameter = skip_annotation(items, next_parameter) if items[next_parameter][0] == '@' else next_parameter + 1
            if next_parameter == stop or items[next_parameter][0] in ('val', 'var') or items[next_parameter + 1][0] == ':':
                break
        cursor = source.matching[cursor] + 1 if cursor in source.matching else cursor + 1
    return items[start + 1:cursor]


def getter_at(source, index):
    items = source.items
    return (index + 3 < len(items) and [value for value, _ in items[index:index + 3]] == ['get', '(', ')']
            and items[index + 3][0] in (':', '=', '{'))


def property_has_getter(source, start, end, initialized):
    items = source.items
    cursor = start
    while cursor < end:
        if getter_at(source, cursor):
            previous, offset = items[cursor - 1]
            at_property_start = cursor == start and not initialized
            after_initializer = cursor > start and previous != '.' and (
                items[cursor + 3][0] in (':', '=') or '\n' in source.text[offset + len(previous):items[cursor][1]]
            )
            if at_property_start or after_initializer:
                return True
        cursor = source.matching[cursor] + 1 if cursor in source.matching else cursor + 1
    while cursor < len(items) and items[cursor][0] == '@':
        cursor = skip_annotation(items, cursor)
    return getter_at(source, cursor)


def read_properties(owner):
    source = owner.source
    items = source.items
    if owner.constructor:
        cursor = owner.constructor[0] + 1
        stop = owner.constructor[1]
        while cursor < stop:
            if items[cursor][0] == '@':
                cursor = skip_annotation(items, cursor)
                continue
            if IDENTIFIER.fullmatch(items[cursor][0]) and cursor + 1 < stop and items[cursor + 1][0] == ':':
                parameter, _ = parse_type(items, cursor + 2)
                owner.parameters[items[cursor][0].strip('`')] = parameter
            if items[cursor][0] in ('val', 'var'):
                name = items[cursor + 1][0].strip('`')
                declared, end = parse_type(items, cursor + 3) if items[cursor + 2][0] == ':' else (None, cursor + 2)
                expression = constructor_initializer(source, end, stop)
                owner.properties[name] = Property(name, cursor, modifiers_before(items, cursor), items[cursor][0] == 'var', declared, expression)
            cursor = source.matching[cursor] + 1 if cursor in source.matching else cursor + 1
    if not owner.body:
        return
    cursor = owner.body[0] + 1
    while cursor < owner.body[1]:
        value = items[cursor][0]
        if value in ('val', 'var'):
            end = declaration_end(source, cursor)
            name = items[cursor + 1][0].strip('`')
            declared, expression = parse_type(items, cursor + 3) if cursor + 2 < end and items[cursor + 2][0] == ':' else (None, cursor + 2)
            marker = items[expression][0] if expression < end else None
            if marker in ('=', 'by'):
                expression += 1
            owner.properties[name] = Property(
                name, cursor, modifiers_before(items, cursor), value == 'var', declared, items[expression:end],
                getter=property_has_getter(source, expression, end, marker == '='), delegated=marker == 'by',
            )
            cursor = end
        elif value == 'fun':
            start = cursor
            cursor += 1
            while cursor < owner.body[1] and items[cursor][0] not in ('(', '{', '=', ';'):
                cursor += 1
            if cursor in source.matching and items[cursor][0] == '(':
                name = items[cursor - 1][0].strip('`')
                cursor = source.matching[cursor] + 1
                declared, cursor = parse_type(items, cursor + 1) if cursor < len(items) and items[cursor][0] == ':' else (None, cursor)
                end = declaration_end(source, cursor - 1)
                expression = cursor + 1 if cursor < end and items[cursor][0] == '=' else cursor
                owner.methods.append(Property(name, start, modifiers_before(items, start), False, declared, items[expression:end]))
                cursor = end
        else:
            cursor = source.matching[cursor] + 1 if cursor in source.matching else cursor + 1


class Model:
    def __init__(self, sources):
        self.sources = sources
        self.declarations = {owner.name: owner for source in sources for owner in source.declarations}
        self.aliases = {}
        for source in sources:
            for index, (value, _) in enumerate(source.items[:-3]):
                if value == 'typealias' and source.items[index + 2][0] == '=':
                    target, _ = parse_type(source.items, index + 3)
                    self.aliases['.'.join(filter(None, (source.package, source.items[index + 1][0])))] = source, target
        for owner in self.declarations.values():
            read_properties(owner)

    def resolve(self, value, source, owner=None, seen=frozenset()):
        if not value:
            return None
        name = value.name
        first, *tail = name.split('.')
        if first in source.imports:
            name = '.'.join([source.imports[first]] + tail)
        else:
            candidates = []
            if owner:
                parts = owner.name.split('.')
                candidates.extend('.'.join(parts[:end] + [name]) for end in range(len(parts), 0, -1))
            candidates.append('.'.join(filter(None, (source.package, name))))
            name = next((candidate for candidate in candidates if candidate in self.declarations or candidate in self.aliases), name)
        arguments = tuple(self.resolve(argument, source, owner, seen) for argument in value.arguments)
        short = name.rsplit('.', 1)[-1]
        if short in MUTABLE_BUILDERS and name not in self.declarations:
            return Type(MUTABLE_BUILDERS[short], arguments)
        if name in self.aliases and name not in seen:
            alias_source, target = self.aliases[name]
            resolved = self.resolve(target, alias_source, seen=seen | {name})
            return Type(resolved.name, arguments or resolved.arguments)
        return Type(name, arguments)

    def property_type(self, owner, prop, seen=frozenset()):
        key = owner.name, prop.name
        if key in seen:
            return None
        seen = seen | {key}
        if prop.declared:
            return self.resolve(prop.declared, owner.source, owner)
        expression = prop.expression
        if not expression:
            return None
        for index, (name, _) in enumerate(expression):
            short = self.resolve(Type(name), owner.source, owner).name.rsplit('.', 1)[-1]
            if short == 'asStateFlow':
                receiver = expression[:max(0, index - 1)]
                base = self.property_type(owner, Property(prop.name + '.receiver', prop.index, set(), False, None, receiver), seen)
                return Type('StateFlow', base.arguments if base else ())
            if short == 'stateIn':
                candidates = []
                for cursor in range(index + 1, len(expression)):
                    inferred = self.expression_type(owner, expression[cursor:], seen)
                    if inferred and inferred.name.rsplit('.', 1)[-1] not in ('SharingStarted', 'Eagerly', 'WhileSubscribed'):
                        candidates.append(inferred)
                payload = next((candidate for candidate in candidates if candidate.name in self.declarations), None)
                if payload is None:
                    base = self.expression_type(owner, expression[:index - 1], seen)
                    payload = base.arguments[0] if base and base.arguments else None
                return Type('StateFlow', (payload,) if payload else ())
        for index, (name, _) in enumerate(expression):
            resolved = self.resolve(Type(name), owner.source, owner)
            short = resolved.name.rsplit('.', 1)[-1]
            if short in ('MutableStateFlow', 'MutableSharedFlow', 'mutableStateOf'):
                generic, end = parse_type(expression, index)
                arguments = self.resolve(generic, owner.source, owner).arguments
                if not arguments and end < len(expression) and expression[end][0] == '(':
                    payload = self.expression_type(owner, expression[end + 1:], seen)
                    arguments = (payload,) if payload else ()
                return Type('MutableState' if short == 'mutableStateOf' else short, arguments)
        return self.initializer_type(owner, expression, seen) or self.expression_type(owner, expression, seen)

    def initializer_type(self, owner, expression, seen=frozenset()):
        if not expression:
            return None
        values = [value for value, _ in expression]
        matching = pairs(expression)
        direct_lambda = values[0] == '{' and matching.get(0) == len(values) - 1
        direct_reference = len(values) == 3 and values[:2] == [':', ':']
        if direct_lambda or direct_reference:
            return Type('Function')
        _, end = parse_type(expression, 0)
        if values[end:end + 2] == [':', ':'] and len(values) == end + 3 and values[-1] != 'class':
            return Type('Function')
        if values[-4:-3] == ['.'] and values[-2:] == ['(', ')'] and values[-3] in COLLECTION_COPIES:
            if not any(start < len(values) - 4 < stop for start, stop in matching.items()):
                base = self.expression_type(owner, expression[:-4], seen)
                return Type(COLLECTION_COPIES[values[-3]], base.arguments if base else ())
        if end in matching and values[end] == '(':
            end = matching[end] + 1
        if end == len(values):
            return self.expression_type(owner, expression, seen)
        return None

    def expression_type(self, owner, expression, seen):
        if not expression:
            return None
        cursor = 0
        if expression[0][0] == 'get':
            cursor = 1
            while cursor < len(expression) and expression[cursor][0] in ('(', ')', '='):
                cursor += 1
        if cursor >= len(expression):
            return None
        literal = expression[cursor][0]
        if literal in ('"', "'", 'null'):
            return Type({'"': 'String', "'": 'Char', 'null': 'Nothing'}[literal])
        value, end = parse_type(expression, cursor)
        if not value:
            return None
        name = value.name
        if name in ('true', 'false'):
            return Type('Boolean')
        if name[0].isdigit():
            return Type('Long' if name.lower().endswith('l') else 'Int')
        parts = name.split('.')
        if parts[0] == 'this':
            parts = parts[1:]
        if not parts:
            return None
        if parts[0] in owner.properties:
            current = self.property_type(owner, owner.properties[parts[0]], seen)
        elif parts[0] in owner.parameters:
            current = self.resolve(owner.parameters[parts[0]], owner.source, owner)
        else:
            resolved = self.resolve(value, owner.source, owner)
            if resolved.name in self.declarations:
                return resolved
            for stop in range(len(parts), 0, -1):
                prefix = self.resolve(Type('.'.join(parts[:stop])), owner.source, owner)
                if prefix.name in self.declarations:
                    current = prefix
                    parts = [parts[stop - 1]] + parts[stop:]
                    break
            else:
                if end >= len(expression) or expression[end][0] != '(':
                    return None
                return resolved if self.value_type_problem(resolved) else prefix
        for part in parts[1:]:
            if not current:
                return None
            if part == 'value' and current.name.rsplit('.', 1)[-1] in FLOW_TYPES:
                current = current.arguments[0] if current.arguments else None
                continue
            target = self.declarations.get(current.name)
            if target and part in target.properties:
                current = self.property_type(target, target.properties[part], seen)
            else:
                return None
        return current

    def inherited(self, owner, seen=frozenset()):
        if owner.name in seen:
            return {}
        result = {}
        for base in owner.bases:
            target = self.declarations.get(self.resolve(base, owner.source, owner).name)
            if target:
                result.update(self.inherited(target, seen | {owner.name}))
        result.update({name: (owner, prop) for name, prop in owner.properties.items() if prop.public})
        return result

    def viewmodel(self, owner, seen=frozenset()):
        if owner.name in seen:
            return False
        for base in owner.bases:
            value = self.resolve(base, owner.source, owner)
            if value.name == 'androidx.lifecycle.ViewModel':
                return True
            target = self.declarations.get(value.name)
            if target and self.viewmodel(target, seen | {owner.name}):
                return True
        return False

    def publishes_state(self, owner, prop, value):
        if value and value.name.rsplit('.', 1)[-1] == 'Flow' and not prop.mutable:
            return False
        if prop.mutable or prop.name in ('state', 'status'):
            return True
        if value and value.name not in self.declarations and value.name.rsplit('.', 1)[-1] in MUTABLE_COLLECTIONS | {'State', 'MutableState'}:
            return True
        if any(name in MUTABLE_BUILDERS for name, _ in prop.expression):
            return True
        if not prop.expression or prop.expression[0][0] != 'get':
            return False
        for name, _ in prop.expression:
            dependency = owner.properties.get(name)
            if dependency and dependency is not prop:
                inferred = self.property_type(owner, dependency)
                if dependency.mutable or inferred and inferred.name.rsplit('.', 1)[-1] in MUTABLE_TYPES | RUNTIME_HANDLES:
                    return True
        return False

    def value_type_problem(self, value):
        short = value.name.rsplit('.', 1)[-1]
        if value.name not in self.declarations:
            if short in CALLBACK_TYPES or re.fullmatch(r'(?:K?Function|SuspendFunction)\d*', short):
                return f'{short} is an executable callback'
            if short in RUNTIME_HANDLES or short.endswith(('InputStream', 'OutputStream', 'Reader', 'Writer')):
                return f'{short} is a runtime handle'
            if short in MUTABLE_TYPES:
                return f'{short} is mutable or untyped'
        return None

    def immutable(self, value, seen=frozenset(), root=False):
        return next(self.immutable_problems(value, seen, root, published=False), None)

    def immutable_problems(self, value, seen=frozenset(), root=False, published=True):
        def nested(value, seen):
            if published:
                yield from self.immutable_problems(value, seen)
            elif problem := self.immutable(value, seen):
                yield problem

        if not value:
            yield 'the state type cannot be inferred; declare its StateFlow type explicitly' if root else 'the property type cannot be inferred; declare it explicitly'
            return
        short = value.name.rsplit('.', 1)[-1]
        if problem := self.value_type_problem(value):
            yield problem
            return
        if root and (short in SCALARS or short in ('List', 'Map', 'Set', 'Collection', 'Pair', 'Triple') or value.name not in self.declarations):
            yield f'{short} must be wrapped in an immutable project state class'
            return
        for argument in value.arguments:
            yield from nested(argument, seen)
        if value.name in seen:
            return
        owner = self.declarations.get(value.name)
        if not owner:
            return
        if owner.kind == 'interface' and 'fun' in owner.modifiers:
            yield f'{short} is a callable contract rather than application data'
            return
        if owner.kind == 'interface' and not owner.modifiers & {'sealed', 'fun'}:
            yield f'{short} is an open interface rather than an immutable value'
            return
        if root and (owner.kind == 'interface' and 'sealed' not in owner.modifiers or owner.modifiers & {'open', 'abstract'} and 'sealed' not in owner.modifiers):
            yield f'{short} must be a final immutable class or sealed state'
            return
        if root and not owner.modifiers & {'data', 'sealed'}:
            yield f'{short} must be a data class or sealed state'
            return
        seen = seen | {value.name}
        for prop in owner.properties.values():
            member = f'{short}.{prop.name}'
            if prop.mutable:
                yield f'{member} is mutable'
            elif published and prop.delegated:
                yield f'{member} uses a property delegate'
            elif published and prop.getter:
                yield f'{member} has a custom getter'
            else:
                inferred = self.initializer_type(owner, prop.expression) if published and prop.declared else None
                if inferred and (problem := self.value_type_problem(inferred)):
                    yield f'{member}: initializer result {problem}'
                else:
                    for problem in nested(self.property_type(owner, prop), seen):
                        yield f'{member}: {problem}'
        for base in owner.bases:
            resolved = self.resolve(base, owner.source, owner)
            if resolved.name in self.declarations:
                yield from nested(resolved, seen)
        if 'sealed' in owner.modifiers:
            for child in self.declarations.values():
                if any(self.resolve(base, child.source, child).name == owner.name for base in child.bases):
                    yield from nested(Type(child.name), seen)


def stateful_type_for(root, path, config, module_configs):
    entry = module_configs.get(path.relative_to(root).parts[0], config) if module_configs else config
    value = entry.get('statefulType') if entry else None
    return value if isinstance(value, str) and value else None


def check(root, *, module=None):
    config = load(root, module=module) if (root / 'android-tooling.json').is_file() else None
    module_configs = {
        name: load(root, module=name)
        for name in config.get('modules', {})
    } if config and module is None else {}
    sources = []
    for path in source_files(root, module):
        source_set = path.relative_to(root).parts[2].lower()
        if source_set.startswith(('test', 'androidtest')) or source_set.endswith('test'):
            continue
        text = path.read_text(encoding='utf-8')
        items = list(tokens(text, templates=False, literal_tokens=True))
        package, imports, _, _ = headers(items)
        source = Source(path, text, items, pairs(items), package, imports)
        read_declarations(source)
        sources.append(source)
    model = Model(sources)
    errors = []
    for owner in model.declarations.values():
        hidden = 'private' in owner.modifiers or any('private' in parent.modifiers and owner.name.startswith(parent.name + '.') for parent in model.declarations.values())
        stateful_type = stateful_type_for(root, owner.source.path, config, module_configs)
        if owner.value or hidden or owner.name == stateful_type:
            continue
        properties = model.inherited(owner)
        typed = [(origin, prop, model.property_type(origin, prop)) for origin, prop in properties.values()]
        flows = [(origin, prop, value) for origin, prop, value in typed if value and value.name.rsplit('.', 1)[-1] in FLOW_TYPES - {'Flow'}]
        method_flows = []
        for method in owner.methods:
            if method.public:
                value = model.property_type(owner, method)
                if value and value.name.rsplit('.', 1)[-1] in FLOW_TYPES - {'Flow'}:
                    method_flows.append(method)
        publishes = any(model.publishes_state(origin, prop, value) for origin, prop, value in typed)
        if not flows and not method_flows and not model.viewmodel(owner) and not publishes:
            continue
        problems = []
        for method in method_flows:
            problems.append((method.index, f'{method.name} publishes observable state through a function'))
        if len(flows) != 1:
            problems.append((owner.index, f'{owner.name} exposes {len(flows)} observable state properties'))
        for origin, prop, value in flows:
            if value.name.rsplit('.', 1)[-1] != 'StateFlow' or prop.mutable:
                problems.append((prop.index if origin is owner else owner.index, f'{prop.name} must be a val StateFlow'))
            else:
                payload = value.arguments[0] if value.arguments else None
                for error in dict.fromkeys(model.immutable_problems(payload, root=True)):
                    problems.append((prop.index if origin is owner else owner.index, f'{prop.name}: {error}'))
        flow_names = {prop.name for _, prop, _ in flows}
        flow_names.update(prop.name for _, prop, value in typed if value and value.name.rsplit('.', 1)[-1] == 'Flow' and not prop.mutable)
        for origin, prop, _ in typed:
            if prop.name not in flow_names and 'const' not in prop.modifiers:
                problems.append((prop.index if origin is owner else owner.index, f'{prop.name} exposes state outside the component StateFlow'))
        for index, problem in problems:
            offset = owner.source.items[index][1]
            line = owner.source.text.count('\n', 0, offset) + 1
            errors.append(f'{owner.source.path.relative_to(root)}:{line}: {problem}. {MESSAGE}')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Stateful components expose one read-only StateFlow of immutable state.')
