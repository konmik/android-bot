import argparse
from dataclasses import dataclass
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


COMPOSER_DESCRIPTOR = 'Landroidx/compose/runtime/Composer;'
EPSILON = 1e-9


@dataclass(frozen=True)
class MethodMetric:
    location: str
    owner: str
    method: str
    is_compose: bool
    complexity: int
    coverage: float
    crap: float
    limit: float


def counter_ratio(counters, name):
    values = counters.get(name)
    if values is None:
        return None
    missed, covered = values
    total = missed + covered
    if total == 0:
        return None
    return covered / total


def method_coverage(counters):
    line = counter_ratio(counters, 'LINE')
    branch = counter_ratio(counters, 'BRANCH')
    if line is not None and branch is not None:
        return min(line, branch)
    if branch is not None:
        return branch
    if line is not None:
        return line
    instruction = counter_ratio(counters, 'INSTRUCTION')
    return 1.0 if instruction is None else instruction


def crap_score(complexity, coverage):
    uncovered = 1.0 - coverage
    return complexity * complexity * (uncovered ** 3) + complexity


def format_limit(limit):
    return str(int(limit)) if float(limit).is_integer() else f'{limit:g}'


def analyze(report_path, *, kotlin_max=6.0, compose_max=8.0):
    root = ET.parse(report_path).getroot()
    metrics = []
    for package in root.findall('package'):
        package_name = package.attrib.get('name', '')
        for cls in package.findall('class'):
            class_name = cls.attrib['name']
            owner = class_name.rsplit('/', 1)[-1]
            source_file = cls.attrib.get('sourcefilename')
            if source_file:
                file_path = f'{package_name}/{source_file}' if package_name else source_file
            else:
                file_path = class_name
            for method in cls.findall('method'):
                counters = {
                    counter.attrib['type']: (
                        int(counter.attrib['missed']),
                        int(counter.attrib['covered']),
                    )
                    for counter in method.findall('counter')
                }
                missed_comp, covered_comp = counters.get('COMPLEXITY', (0, 0))
                complexity = missed_comp + covered_comp
                if complexity <= 0:
                    continue
                is_compose = COMPOSER_DESCRIPTOR in method.attrib.get('desc', '')
                coverage = method_coverage(counters)
                score = crap_score(complexity, coverage)
                limit = compose_max if is_compose else kotlin_max
                line = method.attrib.get('line')
                location = f'{file_path}:{line}' if line else file_path
                metrics.append(MethodMetric(
                    location=location,
                    owner=owner,
                    method=method.attrib['name'],
                    is_compose=is_compose,
                    complexity=complexity,
                    coverage=coverage,
                    crap=score,
                    limit=limit,
                ))
    return metrics


def violations(metrics):
    failing = [item for item in metrics if item.crap > item.limit + EPSILON]
    return sorted(failing, key=lambda item: (-item.crap, item.location, item.owner, item.method))


def format_violation(item):
    kind = 'compose' if item.is_compose else 'kotlin'
    return (
        f'{item.location}: {item.owner}.{item.method} [{kind}] '
        f'CRAP {item.crap:.2f} > {format_limit(item.limit)} '
        f'(complexity={item.complexity}, coverage={item.coverage * 100:.1f}%)'
    )


def run(report_path, *, kotlin_max=6.0, compose_max=8.0):
    if not report_path.is_file():
        return 1, '', f'Coverage report not found: {report_path}'
    metrics = analyze(report_path, kotlin_max=kotlin_max, compose_max=compose_max)
    if not metrics:
        return 1, '', f'Coverage report contains no methods: {report_path}'
    failing = violations(metrics)
    limits = f'kotlin <= {format_limit(kotlin_max)}, compose <= {format_limit(compose_max)}'
    if failing:
        lines = [format_violation(item) for item in failing]
        lines.append(f'CRAP check failed: {len(failing)} method(s) exceed limits ({limits}).')
        return 1, '', '\n'.join(lines)
    return 0, f'CRAP check passed ({len(metrics)} methods checked; {limits}).', ''


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--kotlin-max', type=float, default=6.0)
    parser.add_argument('--compose-max', type=float, default=8.0)
    args = parser.parse_args(argv)
    code, stdout, stderr = run(args.report, kotlin_max=args.kotlin_max, compose_max=args.compose_max)
    if stdout:
        print(stdout)
    if stderr:
        print(stderr, file=sys.stderr)
    return code


if __name__ == '__main__':
    sys.exit(main())
