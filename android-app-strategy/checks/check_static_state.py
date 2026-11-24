import argparse
from dataclasses import replace
import sys

from source_scope import parse_scope, source_files

from check_composition import tokens
from check_dependency_injection import pairs
from check_fqn import headers
from check_state_flows import Declaration, Model, Source, Type, read_declarations


RESOURCES = {
    'Module', 'module', 'AtomicFile', 'Thread', 'Handler', 'Looper', 'Executor',
    'ExecutorService', 'ScheduledExecutorService', 'Executors', 'Timer', 'TimerTask',
    'ReentrantLock', 'Semaphore', 'CountDownLatch', 'Socket', 'ServerSocket',
    'Process', 'RandomAccessFile', 'FileLock', 'PrintStream', 'StringBuffer',
    'AtomicIntegerArray', 'AtomicLongArray', 'AtomicReferenceArray',
    'Lazy', 'lazy',
}
COLLECTION_BUILDERS = {'listOf', 'setOf', 'mapOf', 'arrayOf', 'Pair', 'Triple'}
MESSAGE = 'Mutable state in static context is forbidden. Keep it in an instance owner.'


class StaticModel(Model):
    def immutable(self, value, seen=frozenset(), root=False):
        if value is None:
            return None
        if value.name.rsplit('.', 1)[-1] in RESOURCES:
            return f'{value.name} is mutable or a runtime resource'
        owner = self.declarations.get(value.name)
        if owner:
            if value.name in seen:
                return None
            for prop in owner.properties.values():
                if computed(owner, prop):
                    continue
                if prop.mutable:
                    return f'{owner.name}.{prop.name} is mutable'
                if problem := self.immutable(self.property_type(owner, prop), seen | {value.name}):
                    return f'{owner.name}.{prop.name}: {problem}'
            for base in owner.bases:
                if problem := self.immutable(self.resolve(base, owner.source, owner), seen | {value.name}):
                    return problem
            for argument in value.arguments:
                if problem := self.immutable(argument, seen):
                    return problem
            return None
        return super().immutable(value, seen, root)

    def property_type(self, owner, prop, seen=frozenset()):
        key = owner.name, prop.name
        if key in seen:
            return None
        value = super().property_type(owner, prop, seen)
        if prop.declared and prop.expression:
            inferred = self.property_type(owner, replace(prop, declared=None), seen)
            if inferred:
                return Type('StoredValue', (value, inferred))
        cursor = prop.index + 2
        items = owner.source.items
        while cursor < len(items) and items[cursor][0] not in ('=', 'by', 'get', ';', '}', 'val', 'var', 'fun'):
            cursor += 1
        if cursor + 1 < len(items) and items[cursor][0] == '=' and items[cursor + 1][0] == 'object':
            anonymous = next((declaration for declaration in owner.source.declarations if declaration.kind == 'anonymous' and declaration.index == cursor + 1), None)
            if anonymous:
                return Type(anonymous.name)
        if value is None and prop.expression:
            candidate = self.resolve(Type(prop.expression[0][0]), owner.source, owner)
            if candidate.name.rsplit('.', 1)[-1] in RESOURCES:
                return candidate
        if value and value.name.rsplit('.', 1)[-1] in COLLECTION_BUILDERS:
            arguments = []
            for name, _ in prop.expression[1:]:
                candidate = self.resolve(Type(name), owner.source, owner)
                if candidate.name in self.declarations or candidate.name.rsplit('.', 1)[-1] in RESOURCES or candidate.name != name:
                    arguments.append(candidate)
            return Type(value.name, value.arguments + tuple(arguments))
        if value and value.name not in self.declarations:
            for candidate_owner in self.declarations.values():
                if candidate_owner is not owner and candidate_owner.kind != 'top':
                    continue
                for method in candidate_owner.methods:
                    qualified = f'{candidate_owner.source.package}.{method.name}'
                    if value.name == qualified or value.name == method.name and candidate_owner.source.package == owner.source.package:
                        return self.property_type(candidate_owner, method, seen | {key})
        return value


def computed(owner, prop):
    items = owner.source.items
    cursor = prop.index + 2
    while cursor < len(items):
        value = items[cursor][0]
        if value == 'get':
            return True
        if value in ('=', 'by', ';', '}', 'val', 'var', 'fun', 'class', 'object'):
            return False
        cursor = owner.source.matching[cursor] + 1 if cursor in owner.source.matching else cursor + 1
    return False


def check(root, *, module=None):
    sources = []
    for path in source_files(root, module):
        text = path.read_text(encoding='utf-8')
        items = list(tokens(text, templates=False, literal_tokens=True))
        package, imports, _, _ = headers(items)
        source = Source(path, text, items, pairs(items), package, imports)
        read_declarations(source)
        for index, (value, _) in enumerate(items[:-1]):
            if value != 'object' or items[index + 1][0] not in ('{', ':') or index and items[index - 1][0] == 'companion':
                continue
            cursor = index + 1
            while cursor < len(items) and items[cursor][0] != '{':
                cursor = source.matching[cursor] + 1 if cursor in source.matching else cursor + 1
            if cursor in source.matching:
                source.declarations.append(Declaration(source, f'{package}.{path.stem}$anonymous{index}', index, 'anonymous', set(), None, (cursor, source.matching[cursor]), []))
        source.declarations.append(Declaration(source, f'{package}.{path.stem}$top', 0, 'top', set(), None, (-1, len(items)), []))
        sources.append(source)
    model = StaticModel(sources)
    errors = []
    for owner in model.declarations.values():
        if owner.kind not in ('object', 'top') and 'enum' not in owner.modifiers:
            continue
        for base in owner.bases:
            if problem := model.immutable(model.resolve(base, owner.source, owner)):
                line = owner.source.text.count('\n', 0, owner.source.items[owner.index][1]) + 1
                errors.append(f'{owner.source.path.relative_to(root)}:{line}: {owner.name}: {problem}. {MESSAGE}')
        for prop in owner.properties.values():
            if computed(owner, prop):
                continue
            problem = 'var stores mutable state' if prop.mutable else model.immutable(model.property_type(owner, prop))
            if problem:
                line = owner.source.text.count('\n', 0, owner.source.items[prop.index][1]) + 1
                errors.append(f'{owner.source.path.relative_to(root)}:{line}: {prop.name}: {problem}. {MESSAGE}')
    return errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    arguments = parse_scope(parser)
    errors = check(arguments.root, module=arguments.module)
    if errors:
        print('\n'.join(errors), file=sys.stderr)
        sys.exit(1)
    print('Static contexts contain no mutable state.')
