#!/usr/bin/env python3
"""Read-only Kotlin navigation for this worktree. See docs/code-navigation.md."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
from typing import NamedTuple

ROOT = Path(__file__).resolve().parents[1]


class Route(NamedTuple):
    title: str
    words: list
    entries: list
    tests: list


def routes():
    table = (ROOT / 'docs/code-navigation.md').read_text(encoding='utf-8')
    for line in table.splitlines():
        if not line.startswith('| ') or line.startswith(('| 功能 |', '| ---')):
            continue
        title, keywords, entries, tests = (s.strip() for s in line.strip('|').split('|'))
        targets = [(file, symbol or file) for file, _, symbol in
                   (entry.partition('#') for entry in entries.split())]
        yield Route(title, keywords.split(), targets, tests.split())


def score(route, query):
    # Prefer a named feature over incidental technical words (e.g. 助手气泡 + Markdown).
    words = [route.title, *route.words, *(symbol for _, symbol in route.entries)]
    matched = {word.lower() for word in words if word.lower() in query}
    return (query in matched, route.title.lower() in matched, len(matched),
            max(map(len, matched), default=0))


def run(cmd):
    result = subprocess.run(cmd, cwd=ROOT, text=True, encoding='utf-8', errors='replace',
                            capture_output=True, timeout=20)
    if result.returncode and not (result.returncode == 1 and not result.stderr):
        raise RuntimeError(result.stderr.strip()[:300] or f'{cmd[0]} failed')
    return result.stdout


def inventory():
    files = defaultdict(list)
    listing = run(['git', 'ls-files', '-co', '--exclude-standard', '-z', '--', '*.kt'])
    for path in listing.split('\0'):
        if path:
            files[Path(path).stem].append(path)
    return files


def outline(paths):
    """Only parse candidate files, in one call. Older ast-grep versions lack outline."""
    ranges = defaultdict(list)
    if not paths or not shutil.which('ast-grep'):
        return ranges

    def visit(path, items):
        for item in items:
            span = item['range']
            start, end = span['start']['line'] + 1, span['end']
            ranges[path, item['name']].append((start, end['line'] + int(end['column'] > 0)))
            visit(path, item.get('members', []))

    try:
        data = run(['ast-grep', 'outline', '--items', 'structure', '--json=stream', '--', *paths])
        for line in data.splitlines():
            file = json.loads(line)
            visit(file['path'], file['items'])
    except (OSError, RuntimeError, subprocess.TimeoutExpired, ValueError, KeyError, TypeError):
        print('ast-grep 大纲不可用，改用声明候选行。', file=sys.stderr)
    return ranges


def declaration(name):
    # A cheap prefilter and a fallback for e.g. companion members omitted by outline.
    ident = re.escape(name)
    return re.compile(r'\b(?:(?:class|object|interface|typealias|val|var)\s+|'
                      r'fun\s+(?:<[^()]+>\s+)?(?:[\w.<>?,* ]+\.)?)'
                      rf'(?:`{ident}`|{ident}(?!\w))')


def definitions(targets):
    paths = {path for path, _ in targets if (ROOT / path).is_file() and not (ROOT / path).is_symlink()}
    ranges = outline(sorted(paths))
    for path, name in targets:
        if path not in paths:
            continue
        spans = ranges[path, name]
        if spans:
            for start, end in spans:
                yield f'定义 {path}:{start}-{end}  {name}'
        else:
            pattern = declaration(name)
            with (ROOT / path).open(encoding='utf-8') as source:
                for n, line in enumerate(source, 1):
                    if pattern.search(line) and not line.lstrip().startswith(('//', '*', '/*')):
                        yield f'声明? {path}:{n}  {name}'


def locate(query):
    route = max(routes(), key=lambda r: score(r, query))
    if not score(route, query)[2]:
        return []
    files = inventory()
    targets = [(p, name) for stem, name in route.entries for p in files[stem]]
    print('功能:', route.title)
    return [*definitions(targets), *(f'关联测试 {p}' for t in route.tests for p in files[t])]


def search(name):
    if shutil.which('rg'):
        cmd = ['rg', '--no-config', '--type-add', 'nav:*.kt', '-tnav', '--no-heading',
               '--color=never', '-nH', '-wF', '-e', name, '.']
    else:
        cmd = ['git', '-c', 'core.quotePath=false', 'grep', '-n', '--no-color', '--untracked',
               '-I', '-w', '-F', '-e', name, '--', '*.kt']
    for line in run(cmd).split('\n'):
        match = re.match(r'(?:\./)?(.+?\.kt):(\d+):(.*)', line)
        if not match:
            continue
        path, number, source = match.groups()
        source = source.strip()
        if not source.startswith(('import ', 'package ', '//', '/*', '*')):
            yield path, number, source


def symbols(name, impact, limit):
    pattern = declaration(name)
    candidates = set()
    refs = defaultdict(list)
    for path, number, source in search(name):
        if pattern.search(source):
            candidates.add(path)
        elif impact:
            refs[path].append(number)
    paths = sorted(candidates, key=lambda p: ('/src/main/' not in p, p))
    rows = list(definitions([(path, name) for path in paths[:limit + 1]]))
    if not impact:
        return rows

    tests = {t for r in routes() if any(name == sym for _, sym in r.entries) for t in r.tests}
    linked = set()
    if tests:
        files = inventory()
        linked = {p for t in tests for p in files[t]}
    for path in sorted(set(refs) | linked, key=lambda p: ('/src/main/' not in p, p not in linked, p)):
        nums = refs.get(path, [])
        is_test = '/src/test/' in path or '/src/androidTest/' in path
        label = '关联测试' if path in linked else ('测试引用?' if is_test else '引用?')
        locations = ':' + ','.join(nums[:4]) if nums else ''
        rows.append(f'{label} {path}{locations}' + ('…' if len(nums) > 4 else ''))
    return rows


def main():
    parser = argparse.ArgumentParser(description='在当前脚本所在工作树查 Kotlin 入口，不输出整份源码。')
    parser.add_argument('mode', choices=['locate', 'symbol', 'impact'], help='查功能 / 查定义 / 查定义、引用候选和测试')
    parser.add_argument('query', help='功能关键词（多个词用引号包裹），或单个 Kotlin 标识符')
    parser.add_argument('--limit', type=int, default=12, help='最多显示几条结果（1–40，默认 12）')
    args = parser.parse_args()
    query = args.query.strip()
    if not 1 <= args.limit <= 40:
        parser.error('--limit 需在 1–40 之间')
    if not query or (args.mode != 'locate' and not query.isidentifier()):
        parser.error('请输入功能关键词，或不带括号、类名前缀的单个标识符')
    if args.mode == 'locate':
        rows = locate(query.lower())
    else:
        rows = symbols(query, args.mode == 'impact', args.limit)
    if not rows:
        print('未找到匹配，尝试较短的功能关键词或 rg 字面搜索。', file=sys.stderr)
        return 1
    for row in rows[:args.limit]:
        print(row)
    if len(rows) > args.limit:
        print('… 结果已截断，可调整 --limit 或缩小范围。')
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as exc:
        sys.exit(f'导航失败: {exc}')
