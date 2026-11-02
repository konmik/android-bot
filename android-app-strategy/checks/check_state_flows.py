import argparse
from dataclasses import dataclass, field
from pathlib import Path
import re
import sys

from check_composition import MODIFIERS, skip_annotation, tokens
from check_dependency_injection import pairs
from check_fqn import headers


FLOW_TYPES = {'StateFlow', 'MutableStateFlow', 'Flow', 'SharedFlow', 'MutableSharedFlow', 'State', 'MutableState', 'LiveData', 'MutableLiveData'}
MUTABLE_COLLECTIONS = {'MutableCollection', 'MutableIterable', 'MutableList', 'MutableSet', 'MutableMap', 'MutableIterator', 'ArrayList', 'HashMap', 'HashSet', 'LinkedHashMap', 'LinkedHashSet', 'ArrayDeque', 'LinkedList', 'ConcurrentHashMap', 'ConcurrentLinkedQueue', 'AtomicLong', 'AtomicInteger', 'AtomicBoolean', 'AtomicReference'}
MUTABLE_BUILDERS = {'mutableListOf': 'MutableList', 'mutableSetOf': 'MutableSet', 'mutableMapOf': 'MutableMap', 'arrayListOf': 'ArrayList', 'hashMapOf': 'HashMap', 'hashSetOf': 'HashSet', 'linkedMapOf': 'LinkedHashMap', 'linkedSetOf': 'LinkedHashSet'}
MUTABLE_TYPES = MUTABLE_COLLECTIONS | {'Any', 'Array', 'ByteArray', 'CharArray', 'IntArray', 'LongArray', 'BooleanArray', 'FloatArray', 'DoubleArray', 'ShortArray', 'StringBuilder', 'Date', 'Calendar', 'Bitmap', 'Bundle', 'Intent', 'Context', 'SpeechRecognizer', 'Job', 'Deferred', 'CompletableDeferred', 'CoroutineScope', 'Mutex', 'State', 'MutableState', 'StateFlow', 'MutableStateFlow', 'SharedFlow', 'MutableSharedFlow'}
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
    if index < len(items) and items[index][0] == '(':
        return Type('Function'), index + 1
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
        body = (cursor, source.matching[cursor]) if cursor in source.matching and items[cursor][0] == '{' else None
        parents = [owner.name.rsplit('.', 1)[-1] for owner in source.declarations if owner.body and owner.body[0] < index < owner.body[1]]
        full_name = '.'.join(filter(None, [source.package] + parents + [name]))
        modifiers = modifiers_before(items, index)
        if index and items[index - 1][0] == 'fun':
            modifiers.add('fun')
        source.declarations.append(Declaration(source, full_name, index, kind, modifiers, constructor, body, bases))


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
                owner.properties[name] = Property(name, cursor, modifiers_before(items, cursor), items[cursor][0] == 'var', declared, [])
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
            if expression < end and items[expression][0] in ('=', 'by'):
                expression += 1
            owner.properties[name] = Property(name, cursor, modifiers_before(items, cursor), value == 'var', declared, items[expression:end])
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
        return self.expression_type(owner, expression, seen)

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
                resolved = self.resolve(Type('.'.join(parts[:stop])), owner.source, owner)
                if resolved.name in self.declarations:
                    current = resolved
                    parts = [parts[stop - 1]] + parts[stop:]
                    break
            else:
                return resolved if end < len(expression) and expression[end][0] == '(' else None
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
                if dependency.mutable or inferred and inferred.name.rsplit('.', 1)[-1] in FLOW_TYPES | MUTABLE_TYPES:
                    return True
        return False

    def immutable(self, value, seen=frozenset(), root=False):
        if not value:
            return 'the state type cannot be inferred; declare its StateFlow type explicitly'
        short = value.name.rsplit('.', 1)[-1]
        if short == 'Function':
            return 'function references are executable behavior rather than application data'
        if value.name not in self.declarations and (short in MUTABLE_TYPES or short.endswith(('InputStream', 'OutputStream', 'Reader', 'Writer'))):
            return f'{short} is mutable or a runtime resource'
        if root and (short in SCALARS or short in ('List', 'Map', 'Set', 'Collection', 'Pair', 'Triple') or value.name not in self.declarations):
            return f'{short} must be wrapped in an immutable project state class'
        for argument in value.arguments:
            if error := self.immutable(argument, seen):
                return error
        if value.name in seen:
            return None
        owner = self.declarations.get(value.name)
        if not owner:
            return None
        if owner.kind == 'interface' and 'fun' in owner.modifiers:
            return f'{short} is a callable contract rather than application data'
        if owner.kind == 'interface' and not owner.modifiers & {'sealed', 'fun'}:
            return f'{short} is an open interface rather than an immutable value'
        if root and (owner.kind == 'interface' and 'sealed' not in owner.modifiers or owner.modifiers & {'open', 'abstract'} and 'sealed' not in owner.modifiers):
            return f'{short} must be a final immutable class or sealed state'
        if root and not owner.modifiers & {'data', 'sealed'}:
            return f'{short} must be a data class or sealed state'
        for prop in owner.properties.values():
            if prop.mutable:
                return f'{short}.{prop.name} is mutable'
            if error := self.immutable(self.property_type(owner, prop), seen | {value.name}):
                return f'{short}.{prop.name}: {error}'
        for base in owner.bases:
            resolved = self.resolve(base, owner.source, owner)
            if resolved.name in self.declarations:
                if error := self.immutable(resolved, seen | {value.name}):
                    return error
        if 'sealed' in owner.modifiers:
            for child in self.declarations.values():
                if any(self.resolve(base, child.source, child).name == owner.name for base in child.bases):
                    if error := self.immutable(Type(child.name), seen | {value.name}):
                        return error
        return None


def check(root):
    sources = []
    for path in sorted(root.glob('*/src/**/*.kt')):
        source_set = path.relative_to(root).parts[2].lower()
        if source_set.startswith(('test', 'androidtest')) or source_set.endswith('test'):
            continue
        text = path.read_text(encoding='utf-8')
        items = list(tokens(text, templates=False))
        package, imports, _, _ = headers(items)
        source = Source(path, text, items, pairs(items), package, imports)
        read_declarations(source)
        sources.append(source)
    model = Model(sources)
    errors = []
    for owner in model.declarations.values():
        hidden = 'private' in owner.modifiers or any('private' in parent.modifiers and owner.name.startswith(parent.name + '.') for parent in model.declarations.values())
        if owner.value or hidden:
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
            elif error := model.immutable(value.arguments[0] if value.arguments else None, root=True):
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
    parser.add_argument('--root', type=Path, default=Path.cwd())
    errors = check(parser.parse_args().root)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Stateful components expose one read-only StateFlow of immutable state.')
