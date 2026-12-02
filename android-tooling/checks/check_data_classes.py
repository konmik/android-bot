import argparse
from dataclasses import dataclass, field
from pathlib import Path
import re
import sys

from source_scope import parse_scope, source_files

from check_composition import MODIFIERS, skip_annotation, tokens
from check_dependency_injection import pairs
from check_fqn import headers


IDENTIFIER = re.compile(r'\w+|`[^`]+`')
FUNCTION_TYPE_NAME = re.compile(r'^(?:K?(?:Suspend)?)?Function(?:\d+|N)?$')
NON_TYPE_KEYWORDS = frozenset({
    'as', 'class', 'do', 'else', 'false', 'for', 'fun', 'if', 'import', 'in',
    'interface', 'is', 'null', 'object', 'package', 'return', 'super', 'this',
    'throw', 'true', 'try', 'typealias', 'val', 'var', 'when', 'while',
})
MEMBER_KEYWORDS = frozenset({
    'class', 'constructor', 'fun', 'init', 'interface', 'object', 'typealias',
    'val', 'var',
})
CONSTRUCTOR_PREFIX_KEYWORDS = frozenset({
    'actual', 'constructor', 'expect', 'internal', 'private', 'protected',
    'public',
})
CALLABLE_INTERFACES = frozenset({
    'BiConsumer',
    'BiFunction',
    'BinaryOperator',
    'BiPredicate',
    'BooleanSupplier',
    'Callable',
    'Consumer',
    'DoubleBinaryOperator',
    'DoubleConsumer',
    'DoubleFunction',
    'DoublePredicate',
    'DoubleSupplier',
    'DoubleToIntFunction',
    'DoubleToLongFunction',
    'DoubleUnaryOperator',
    'Function',
    'IntBinaryOperator',
    'IntConsumer',
    'IntFunction',
    'IntPredicate',
    'IntSupplier',
    'IntToDoubleFunction',
    'IntToLongFunction',
    'IntUnaryOperator',
    'KCallable',
    'LongBinaryOperator',
    'LongConsumer',
    'LongFunction',
    'LongPredicate',
    'LongSupplier',
    'LongToDoubleFunction',
    'LongToIntFunction',
    'LongUnaryOperator',
    'ObjDoubleConsumer',
    'ObjIntConsumer',
    'ObjLongConsumer',
    'Predicate',
    'Runnable',
    'Supplier',
    'ToDoubleBiFunction',
    'ToDoubleFunction',
    'ToIntBiFunction',
    'ToIntFunction',
    'ToLongBiFunction',
    'ToLongFunction',
    'UnaryOperator',
})
ADVICE = 'Keep only primary-constructor data fields.'


@dataclass(frozen=True)
class TypeRef:
    name: str
    arguments: tuple['TypeRef', ...] = ()


@dataclass(frozen=True)
class ConstructorProperty:
    name: str
    offset: int
    modifiers: frozenset[str]
    declared: TypeRef | None
    default_tokens: tuple[tuple[str, int], ...]


@dataclass(frozen=True)
class DataClass:
    source: 'SourceFile'
    name: str
    offset: int
    constructor_properties: tuple[ConstructorProperty, ...]
    delegated_supertype: int | None
    body_range: tuple[int, int] | None
    enclosing: tuple[str, ...] = ()


@dataclass
class SourceFile:
    path: Path
    text: str
    items: list
    matching: dict
    package: str
    imports: dict
    data_classes: list[DataClass] = field(default_factory=list)
    fun_interfaces: set[str] = field(default_factory=set)
    aliases: dict[str, TypeRef] = field(default_factory=dict)
    wildcard_imports: tuple[str, ...] = ()
    alias_enclosing: dict[str, tuple[str, ...]] = field(default_factory=dict)


def _is_identifier(token):
    return bool(IDENTIFIER.fullmatch(token))


def _is_type_identifier(token):
    return _is_identifier(token) and (token.startswith('`') or token not in NON_TYPE_KEYWORDS)


def _has_newline_between(text, items, first, second):
    prev_value, prev_offset = items[first]
    return '\n' in text[prev_offset + len(prev_value):items[second][1]]


def _skip_angles(items, index):
    if index >= len(items) or items[index][0] != '<':
        return index
    depth = 1
    cursor = index + 1
    while cursor < len(items) and depth:
        value = items[cursor][0]
        if value == '<':
            depth += 1
        elif value == '>':
            depth -= 1
        cursor += 1
    return cursor


def _parse_function_tail(items, index, matching):
    if index not in matching or items[index][0] != '(':
        return None, index
    after = matching[index] + 1
    if after + 1 < len(items) and items[after][0] == '-' and items[after + 1][0] == '>':
        return_type, end = parse_type_ref(items, after + 2, matching)
        if return_type is not None:
            return TypeRef('Function'), end
        return TypeRef('Function'), after + 2
    return None, index


def _skip_type_annotation(items, index, matching):
    cursor = index + 1
    if cursor < len(items) and _is_identifier(items[cursor][0]):
        cursor += 1
        while cursor + 1 < len(items) and items[cursor][0] in ('.', ':'):
            cursor += 2
    if cursor in matching and items[cursor][0] == '(':
        after = matching[cursor] + 1
        if after + 1 < len(items) and items[after][0] == '-' and items[after + 1][0] == '>':
            return cursor
        if after < len(items) and items[after][0] == '?':
            return cursor
        if after + 1 < len(items) and items[after][0] == '.' and items[after + 1][0] == '(':
            return cursor
    return skip_annotation(items, index)


def _parse_type_arguments(items, index, matching):
    if index >= len(items) or items[index][0] != '<':
        return None, None
    cursor = index + 1
    arguments = []
    while cursor < len(items) and items[cursor][0] != '>':
        tok = items[cursor][0]
        if tok in (',', '*'):
            cursor += 1
            continue
        while cursor < len(items) and items[cursor][0] == '@':
            cursor = _skip_type_annotation(items, cursor, matching)
        if cursor < len(items) and items[cursor][0] in ('in', 'out'):
            cursor += 1
        if cursor < len(items) and items[cursor][0] == '*':
            cursor += 1
            continue
        if cursor < len(items) and items[cursor][0] == '>':
            break
        argument, end = parse_type_ref(items, cursor, matching)
        if argument is None or end == cursor:
            return None, None
        arguments.append(argument)
        cursor = end
        if cursor < len(items) and items[cursor][0] == ',':
            cursor += 1
    if cursor < len(items) and items[cursor][0] == '>':
        return arguments, cursor + 1
    return None, None


def parse_type_ref(items, index, matching):
    cursor = index
    saw_suspend = False
    while cursor < len(items):
        tok = items[cursor][0]
        if tok == '@':
            cursor = _skip_type_annotation(items, cursor, matching)
            continue
        if tok == 'context' and cursor + 1 in matching and items[cursor + 1][0] == '(':
            after_ctx = matching[cursor + 1] + 1
            candidate, end = parse_type_ref(items, after_ctx, matching)
            if candidate is not None and candidate.name == 'Function':
                return candidate, end
            break
        if tok == 'suspend':
            saw_suspend = True
            cursor += 1
            continue
        break
    if cursor >= len(items):
        return None, index
    if items[cursor][0] == '(' and cursor in matching:
        fn_type, fn_end = _parse_function_tail(items, cursor, matching)
        if fn_type is not None:
            return fn_type, fn_end
        close = matching[cursor]
        inner, inner_end = parse_type_ref(items, cursor + 1, matching)
        if inner is not None and inner_end == close:
            end = close + 1
            while end < len(items) and items[end][0] == '?':
                end += 1
            if end + 1 < len(items) and items[end][0] == '.' and items[end + 1][0] == '(':
                fn_type, fn_end = _parse_function_tail(items, end + 1, matching)
                if fn_type is not None:
                    return fn_type, fn_end
            if saw_suspend and inner.name != 'Function':
                return None, index
            return inner, end
        return None, index
    if not _is_type_identifier(items[cursor][0]):
        return None, index
    parts = [items[cursor][0].strip('`')]
    cursor += 1
    arguments = []
    while True:
        if cursor < len(items) and items[cursor][0] == '<':
            parsed_args, after_args = _parse_type_arguments(items, cursor, matching)
            if after_args is not None:
                arguments.extend(parsed_args)
                cursor = after_args
        if cursor + 1 < len(items) and items[cursor][0] == '.' and _is_type_identifier(items[cursor + 1][0]):
            parts.append(items[cursor + 1][0].strip('`'))
            cursor += 2
            continue
        break
    while cursor < len(items) and items[cursor][0] == '?':
        cursor += 1
    if cursor + 1 < len(items) and items[cursor][0] == '&':
        rhs, rhs_end = parse_type_ref(items, cursor + 1, matching)
        if rhs is not None:
            cursor = rhs_end
    if cursor + 1 < len(items) and items[cursor][0] == '.' and items[cursor + 1][0] == '(':
        fn_type, fn_end = _parse_function_tail(items, cursor + 1, matching)
        if fn_type is not None:
            return fn_type, fn_end
    if saw_suspend:
        return None, index
    return TypeRef('.'.join(parts), tuple(arguments)), cursor


def _collect_wildcard_imports(items, ignored):
    wildcards = []
    index = 0
    while index < len(items):
        if index in ignored and items[index][0] == 'import':
            cursor = index + 1
            parts = []
            while cursor < len(items) and cursor in ignored and items[cursor][0] not in (';', 'as'):
                tok = items[cursor][0]
                if tok != '.':
                    parts.append(tok.strip('`'))
                cursor += 1
            if len(parts) >= 2 and parts[-1] == '*':
                wildcards.append('.'.join(parts[:-1]))
            index = cursor
            continue
        index += 1
    return tuple(wildcards)


def _is_fun_interface_ahead(items, index):
    cursor = index + 1
    while cursor < len(items):
        tok = items[cursor][0]
        if tok == '@':
            cursor = skip_annotation(items, cursor)
            continue
        if tok in MODIFIERS:
            cursor += 1
            continue
        return tok == 'interface'
    return False


def _starts_declaration_boundary(text, items, index):
    if index == 0:
        return True
    if items[index - 1][0] in ('{', '}', ';'):
        return True
    return _has_newline_between(text, items, index - 1, index)


def _skip_delegate_expression(text, items, index, matching):
    cursor = index
    while cursor < len(items):
        tok = items[cursor][0]
        if tok in (',', ';', 'where', '}'):
            break
        if tok == '{':
            break
        if cursor > index and _has_newline_between(text, items, cursor - 1, cursor):
            if tok == '@' or tok in MODIFIERS or tok in MEMBER_KEYWORDS or tok in ('package', 'import'):
                break
        if tok == 'object':
            cursor += 1
            while cursor < len(items) and items[cursor][0] not in ('{', ';', ','):
                cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
            if cursor in matching and items[cursor][0] == '{':
                cursor = matching[cursor] + 1
            continue
        if cursor in matching:
            cursor = matching[cursor] + 1
        else:
            cursor += 1
    return cursor


def _parse_class_header(text, items, cursor, matching):
    if cursor < len(items) and items[cursor][0] == '<':
        cursor = _skip_angles(items, cursor)
    while cursor < len(items):
        tok = items[cursor][0]
        if tok == '@':
            cursor = skip_annotation(items, cursor)
            continue
        if tok in CONSTRUCTOR_PREFIX_KEYWORDS:
            cursor += 1
            continue
        break
    ctor_range = None
    if cursor in matching and items[cursor][0] == '(':
        ctor_range = (cursor, matching[cursor])
        cursor = ctor_range[1] + 1
    delegated_supertype = None
    if cursor < len(items) and items[cursor][0] == ':':
        cursor += 1
        while cursor < len(items):
            super_type, next_cursor = parse_type_ref(items, cursor, matching)
            if super_type is None:
                break
            cursor = next_cursor
            if cursor in matching and items[cursor][0] == '(':
                cursor = matching[cursor] + 1
            if cursor < len(items) and items[cursor][0] == 'by':
                if delegated_supertype is None:
                    delegated_supertype = items[cursor][1]
                cursor = _skip_delegate_expression(text, items, cursor + 1, matching)
            if cursor < len(items) and items[cursor][0] == ',':
                cursor += 1
                continue
            break
    if cursor < len(items) and items[cursor][0] == 'where':
        cursor += 1
        while cursor + 2 < len(items) and _is_identifier(items[cursor][0]) and items[cursor + 1][0] == ':':
            bound, end = parse_type_ref(items, cursor + 2, matching)
            if bound is None:
                break
            cursor = end
            if cursor < len(items) and items[cursor][0] == ',':
                cursor += 1
                continue
            break
    body_range = (cursor, matching[cursor]) if cursor in matching and items[cursor][0] == '{' else None
    return ctor_range, delegated_supertype, body_range


def _looks_like_next_parameter(items, index, limit):
    cursor = index
    while cursor < limit:
        tok = items[cursor][0]
        if tok == '@':
            cursor = skip_annotation(items, cursor)
            continue
        if tok in MODIFIERS:
            cursor += 1
            continue
        break
    if cursor >= limit:
        return True
    if items[cursor][0] in ('val', 'var'):
        return True
    return cursor + 1 < limit and _is_identifier(items[cursor][0]) and items[cursor + 1][0] == ':'


def _parse_constructor_properties(items, ctor_range, matching):
    if ctor_range is None:
        return ()
    start, limit = ctor_range
    cursor = start + 1
    properties = []
    while cursor < limit:
        if items[cursor][0] == ',':
            cursor += 1
            continue
        param_modifiers = set()
        while cursor < limit:
            tok = items[cursor][0]
            if tok == '@':
                cursor = skip_annotation(items, cursor)
                continue
            if tok in MODIFIERS:
                param_modifiers.add(tok)
                cursor += 1
                continue
            break
        if cursor >= limit:
            break
        if items[cursor][0] in ('val', 'var'):
            cursor += 1
        if cursor >= limit or not _is_identifier(items[cursor][0]):
            while cursor < limit and items[cursor][0] != ',':
                cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
            cursor += 1
            continue
        name = items[cursor][0].strip('`')
        offset = items[cursor][1]
        cursor += 1
        declared = None
        if cursor < limit and items[cursor][0] == ':':
            declared, cursor = parse_type_ref(items, cursor + 1, matching)
        default_tokens = ()
        if cursor < limit and items[cursor][0] == '=':
            expr_start = cursor + 1
            cursor = expr_start
            while cursor < limit:
                if items[cursor][0] == ',' and _looks_like_next_parameter(items, cursor + 1, limit):
                    break
                cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
            default_tokens = tuple(items[expr_start:cursor])
        else:
            while cursor < limit and items[cursor][0] != ',':
                cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        properties.append(ConstructorProperty(
            name=name,
            offset=offset,
            modifiers=frozenset(param_modifiers),
            declared=declared,
            default_tokens=default_tokens,
        ))
        if cursor < limit and items[cursor][0] == ',':
            cursor += 1
    return tuple(properties)


def _scan_source(path):
    text = path.read_text(encoding='utf-8')
    items = list(tokens(text, templates=False, literal_tokens=True))
    matching = pairs(items)
    package, imports, ignored, _ = headers(items)
    wildcards = _collect_wildcard_imports(items, ignored)
    source = SourceFile(
        path=path,
        text=text,
        items=items,
        matching=matching,
        package=package,
        imports=imports,
        wildcard_imports=wildcards,
    )
    scope_stack = []
    modifiers = set()
    can_modify = False
    index = 0
    while index < len(items):
        while scope_stack and index > scope_stack[-1][0]:
            scope_stack.pop()
        if index in ignored:
            modifiers.clear()
            can_modify = False
            index += 1
            continue
        value, offset = items[index]
        if value == '@':
            if not modifiers and not can_modify:
                can_modify = _starts_declaration_boundary(text, items, index)
            index = skip_annotation(items, index)
            continue
        if value in MODIFIERS:
            if not modifiers and not can_modify:
                can_modify = _starts_declaration_boundary(text, items, index)
            if can_modify:
                modifiers.add(value)
            index += 1
            continue
        if value == 'fun' and _is_fun_interface_ahead(items, index):
            if not modifiers and not can_modify:
                can_modify = _starts_declaration_boundary(text, items, index)
            if can_modify:
                modifiers.add('fun')
            index += 1
            continue
        prev = items[index - 1][0] if index > 0 else None
        enclosing = tuple(name for _, name in scope_stack)
        if value == 'typealias' and prev not in ('.', ':') and index + 1 < len(items) and _is_identifier(items[index + 1][0]):
            alias_name = items[index + 1][0].strip('`')
            cursor = index + 2
            if cursor < len(items) and items[cursor][0] == '<':
                cursor = _skip_angles(items, cursor)
            if cursor < len(items) and items[cursor][0] == '=':
                target, _ = parse_type_ref(items, cursor + 1, matching)
                if target is not None:
                    qualified = '.'.join(filter(None, [package, *enclosing, alias_name]))
                    source.aliases[qualified] = target
                    source.alias_enclosing[qualified] = enclosing
            modifiers.clear()
            can_modify = False
            index += 1
            continue
        if value in ('class', 'interface', 'object') and prev not in ('.', ':'):
            decl_name = None
            header_start = None
            if value == 'object':
                if index + 1 < len(items) and _is_identifier(items[index + 1][0]):
                    decl_name = items[index + 1][0].strip('`')
                    header_start = index + 2
                elif 'companion' in modifiers and index + 1 < len(items) and items[index + 1][0] in (':', '{'):
                    decl_name = 'Companion'
                    header_start = index + 1
            elif index + 1 < len(items) and _is_identifier(items[index + 1][0]):
                decl_name = items[index + 1][0].strip('`')
                header_start = index + 2
            if decl_name is not None and header_start is not None:
                ctor_range, delegated_supertype, body_range = _parse_class_header(text, items, header_start, matching)
                if value == 'interface' and 'fun' in modifiers:
                    qualified = '.'.join(filter(None, [package, *enclosing, decl_name]))
                    source.fun_interfaces.add(qualified)
                if value == 'class' and 'data' in modifiers:
                    props = _parse_constructor_properties(items, ctor_range, matching)
                    source.data_classes.append(DataClass(
                        source=source,
                        name=decl_name,
                        offset=offset,
                        constructor_properties=props,
                        delegated_supertype=delegated_supertype,
                        body_range=body_range,
                        enclosing=enclosing,
                    ))
                if body_range is not None:
                    scope_stack.append((body_range[1], decl_name))
            modifiers.clear()
            can_modify = False
            index += 1
            continue
        modifiers.clear()
        can_modify = False
        index += 1
    return source


class TypeIndex:
    def __init__(self, sources):
        self.fun_interfaces = set()
        self.aliases = {}
        for source in sources:
            self.fun_interfaces.update(source.fun_interfaces)
            for qualified, target in source.aliases.items():
                self.aliases[qualified] = (target, source, source.alias_enclosing.get(qualified, ()))

    def _candidates(self, raw_name, source, enclosing_names):
        candidates = []
        first, *rest = raw_name.split('.')
        if first in source.imports:
            resolved = '.'.join([source.imports[first], *rest])
            candidates.append(resolved)
        if raw_name in source.imports and source.imports[raw_name] not in candidates:
            candidates.append(source.imports[raw_name])
        for depth in range(len(enclosing_names), 0, -1):
            prefix = '.'.join(filter(None, [source.package, *enclosing_names[:depth]]))
            candidate = f'{prefix}.{raw_name}' if prefix else raw_name
            if candidate not in candidates:
                candidates.append(candidate)
        if source.package:
            same_pkg = f'{source.package}.{raw_name}'
            if same_pkg not in candidates:
                candidates.append(same_pkg)
        for wild in source.wildcard_imports:
            candidate = f'{wild}.{raw_name}'
            if candidate not in candidates:
                candidates.append(candidate)
        if raw_name not in candidates:
            candidates.append(raw_name)
        return candidates

    def _builtin_callable(self, name):
        simple = name.rsplit('.', 1)[-1]
        return simple in CALLABLE_INTERFACES or bool(FUNCTION_TYPE_NAME.fullmatch(simple))

    def callable_reason(self, type_ref, source, enclosing_names=(), seen=frozenset()):
        if type_ref is None:
            return None
        if type_ref.name == 'Function':
            return 'function type'
        candidates = self._candidates(type_ref.name, source, enclosing_names)
        for candidate in candidates:
            if candidate in self.fun_interfaces:
                return f'functional interface {type_ref.name}'
        for candidate in candidates:
            if candidate in self.aliases:
                if candidate in seen:
                    break
                target, alias_source, alias_enclosing = self.aliases[candidate]
                nested = self.callable_reason(target, alias_source, alias_enclosing, seen | {candidate})
                if nested:
                    return f'typealias {type_ref.name} ({nested})'
                break
        for candidate in candidates:
            if self._builtin_callable(candidate):
                return f'callable type {type_ref.name}'
        for argument in type_ref.arguments:
            nested = self.callable_reason(argument, source, enclosing_names, seen)
            if nested:
                return nested
        return None


def _default_callable_reason(default_tokens):
    if not default_tokens:
        return None
    sub_matching = pairs(default_tokens)
    start = 0
    end = len(default_tokens)
    while start < end and default_tokens[start][0] == '(' and sub_matching.get(start) == end - 1:
        start += 1
        end -= 1
    if start >= end:
        return None
    if default_tokens[start][0] == '{' and sub_matching.get(start) == end - 1:
        return 'lambda default value'
    if (
        end - start >= 3
        and _is_identifier(default_tokens[start][0])
        and default_tokens[start + 1][0] == '@'
        and default_tokens[start + 2][0] == '{'
        and sub_matching.get(start + 2) == end - 1
    ):
        return 'lambda default value'
    if default_tokens[start][0] == 'fun' or (
        end - start >= 2 and default_tokens[start][0] == 'suspend' and default_tokens[start + 1][0] == 'fun'
    ):
        return 'anonymous function default value'
    cursor = start
    while cursor < end:
        tok = default_tokens[cursor][0]
        if cursor in sub_matching:
            cursor = sub_matching[cursor] + 1
            continue
        if (
            tok == ':'
            and cursor + 2 == end - 1
            and default_tokens[cursor + 1][0] == ':'
            and _is_identifier(default_tokens[cursor + 2][0])
            and default_tokens[cursor + 2][0] != 'class'
        ):
            return 'callable reference default value'
        cursor += 1
    return None


def _starts_member_at(items, index, limit):
    cursor = index
    while cursor < limit:
        tok = items[cursor][0]
        if tok == '@':
            cursor = skip_annotation(items, cursor)
            continue
        if tok in MODIFIERS:
            cursor += 1
            continue
        break
    if cursor >= limit:
        return False
    tok = items[cursor][0]
    if tok == 'class' and cursor > 0 and items[cursor - 1][0] in ('.', ':'):
        return False
    if tok in MEMBER_KEYWORDS:
        return True
    return False


def _skip_member(text, items, index, limit, matching, kind):
    cursor = index + 1
    if kind == 'init':
        while cursor < limit and items[cursor][0] != '{':
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        if cursor in matching and items[cursor][0] == '{':
            return matching[cursor] + 1
        return cursor
    if kind == 'typealias':
        while cursor < limit and items[cursor][0] != '=':
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        if cursor < limit and items[cursor][0] == '=':
            _, end = parse_type_ref(items, cursor + 1, matching)
            return end
        return cursor
    if kind == 'constructor':
        while cursor < limit and items[cursor][0] != '(':
            cursor += 1
        if cursor in matching and items[cursor][0] == '(':
            cursor = matching[cursor] + 1
        if cursor < limit and items[cursor][0] == ':':
            cursor += 1
            while cursor < limit and items[cursor][0] not in ('(', '{', ';'):
                cursor += 1
            if cursor in matching and items[cursor][0] == '(':
                cursor = matching[cursor] + 1
        if cursor in matching and items[cursor][0] == '{':
            return matching[cursor] + 1
        return cursor
    if kind in ('class', 'interface', 'object'):
        while cursor < limit:
            tok = items[cursor][0]
            if tok == ';':
                return cursor + 1
            if tok == '{' and cursor in matching:
                return matching[cursor] + 1
            if _has_newline_between(text, items, cursor - 1, cursor) and _starts_member_at(items, cursor, limit):
                return cursor
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        return cursor
    if kind == 'fun':
        while cursor < limit:
            tok = items[cursor][0]
            if tok == ';':
                return cursor + 1
            if tok == '{' and cursor in matching:
                return matching[cursor] + 1
            if tok == '=':
                cursor += 1
                break
            if _has_newline_between(text, items, cursor - 1, cursor) and _starts_member_at(items, cursor, limit):
                return cursor
            cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        else:
            return cursor
    while cursor < limit:
        tok = items[cursor][0]
        if tok == ';':
            return cursor + 1
        if _has_newline_between(text, items, cursor - 1, cursor) and _starts_member_at(items, cursor, limit):
            return cursor
        if tok == 'object' and cursor > 0 and items[cursor - 1][0] not in ('=', ':', '(', ',', 'return'):
            return cursor
        if tok in ('val', 'var', 'init', 'constructor', 'interface', 'typealias'):
            return cursor
        if tok == 'fun' and cursor > 0 and items[cursor - 1][0] not in ('=', '(', ',', 'return'):
            return cursor
        if tok == 'class' and cursor > 0 and items[cursor - 1][0] not in ('.', ':'):
            return cursor
        cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
    return cursor


def _declared_member_name(items, index, limit, matching):
    cursor = index + 1
    if cursor < limit and items[cursor][0] == '<':
        cursor = _skip_angles(items, cursor)
    name = None
    while cursor < limit:
        tok = items[cursor][0]
        if tok in ('(', ':', '=', '{', ';', 'by', 'where'):
            break
        if _is_identifier(tok):
            name = tok.strip('`')
            cursor += 1
            if cursor < limit and items[cursor][0] == '<':
                cursor = _skip_angles(items, cursor)
            if cursor < limit and items[cursor][0] == '?':
                cursor += 1
            continue
        if tok == '.':
            cursor += 1
            continue
        break
    return name


def _check_body(root, dc):
    errors = []
    source = dc.source
    items = source.items
    matching = source.matching
    open_brace, close_brace = dc.body_range
    cursor = open_brace + 1
    modifiers = set()
    found_member = False
    while cursor < close_brace:
        tok, offset = items[cursor]
        if tok == ';':
            modifiers.clear()
            cursor += 1
            continue
        if tok == '@':
            cursor = skip_annotation(items, cursor)
            continue
        if tok in MODIFIERS:
            modifiers.add(tok)
            cursor += 1
            continue
        if tok == 'fun' and _is_fun_interface_ahead(items, cursor):
            modifiers.add('fun')
            cursor += 1
            continue
        line = source.text.count('\n', 0, offset) + 1
        rel = source.path.relative_to(root)
        if tok == 'fun':
            found_member = True
            name = _declared_member_name(items, cursor, close_brace, matching)
            label = f'override function {name}' if 'override' in modifiers and name else (
                'override function' if 'override' in modifiers else (f'function {name}' if name else 'function')
            )
            errors.append(f'{rel}:{line}: Data class {dc.name} must not declare {label}. {ADVICE}')
            cursor = _skip_member(source.text, items, cursor, close_brace, matching, 'fun')
            modifiers.clear()
            continue
        if tok in ('val', 'var'):
            found_member = True
            name = _declared_member_name(items, cursor, close_brace, matching)
            label = f'override property {name}' if 'override' in modifiers and name else (
                'override property' if 'override' in modifiers else (f'body property {name}' if name else 'body property')
            )
            errors.append(f'{rel}:{line}: Data class {dc.name} must not declare {label}. {ADVICE}')
            cursor = _skip_member(source.text, items, cursor, close_brace, matching, tok)
            modifiers.clear()
            continue
        if tok == 'init':
            found_member = True
            errors.append(f'{rel}:{line}: Data class {dc.name} must not declare an init block. {ADVICE}')
            cursor = _skip_member(source.text, items, cursor, close_brace, matching, 'init')
            modifiers.clear()
            continue
        if tok == 'constructor':
            found_member = True
            errors.append(f'{rel}:{line}: Data class {dc.name} must not declare a secondary constructor. {ADVICE}')
            cursor = _skip_member(source.text, items, cursor, close_brace, matching, 'constructor')
            modifiers.clear()
            continue
        if tok in ('object', 'class', 'interface', 'typealias'):
            found_member = True
            kind = 'companion object' if tok == 'object' and 'companion' in modifiers else tok
            errors.append(f'{rel}:{line}: Data class {dc.name} must not declare a nested {kind}. {ADVICE}')
            cursor = _skip_member(source.text, items, cursor, close_brace, matching, tok)
            modifiers.clear()
            continue
        cursor = matching[cursor] + 1 if cursor in matching else cursor + 1
        modifiers.clear()
    if not found_member:
        line = source.text.count('\n', 0, items[open_brace][1]) + 1
        rel = source.path.relative_to(root)
        errors.append(f'{rel}:{line}: Data class {dc.name} must not have a class body. {ADVICE}')
    return errors


def check(root, *, module=None):
    sources = [_scan_source(path) for path in source_files(root, module)]
    type_index = TypeIndex(sources)
    errors = []
    for source in sources:
        rel = source.path.relative_to(root)
        for dc in source.data_classes:
            for prop in dc.constructor_properties:
                line = source.text.count('\n', 0, prop.offset) + 1
                if 'override' in prop.modifiers:
                    errors.append(f'{rel}:{line}: Data class {dc.name} must not declare override property {prop.name}. {ADVICE}')
                reason = type_index.callable_reason(prop.declared, source, dc.enclosing)
                if reason:
                    errors.append(f'{rel}:{line}: Data class {dc.name} property {prop.name} must not hold a function pointer ({reason}). {ADVICE}')
                else:
                    default_reason = _default_callable_reason(prop.default_tokens)
                    if default_reason:
                        errors.append(f'{rel}:{line}: Data class {dc.name} property {prop.name} must not hold a function pointer ({default_reason}). {ADVICE}')
            if dc.delegated_supertype is not None:
                line = source.text.count('\n', 0, dc.delegated_supertype) + 1
                errors.append(f'{rel}:{line}: Data class {dc.name} must not use interface delegation. {ADVICE}')
            if dc.body_range is not None:
                errors.extend(_check_body(root, dc))
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Data classes contain only primary-constructor data fields.')
