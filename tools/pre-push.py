"""Choose local checks, not CI coverage. Emit only fixed scope names, never paths."""
import os
import subprocess
import sys


# Only these modules use the Android library Debug unit-test task.
LIBRARIES = {'common', 'document', 'material3', 'mediagen', 'oauth', 'search',
             'speech', 'terminal', 'ui', 'web', 'workspace'}


def scopes(path):
    root, _, rest = path.partition('/')
    if path == 'docs/code-navigation.md':
        return {'nav'}
    if path.endswith('.md') and (not rest or root in {'docs', '.agents', 'tools'}
                                or rest == 'README.md' or path in {'web-ui/AGENTS.md', 'web-ui/CLAUDE.md'}):
        return set()
    if root == 'web-ui':
        return {'web'}
    if root in {'tools', '.github'}:
        return {'tools'}
    if path.startswith(('app/src/androidTest/', 'app/src/mock/',
                        'app/src/test/resources/history-v1/')):
        return {'device'}
    if path.startswith(('core/storage/src/', 'core/storage/schemas/')):
        return {'storage', 'app', 'device'}
    if path.startswith('acp/src/'):
        return {'acp', 'app', 'device'} if rest.startswith('src/main/') else {'acp'}
    if path.startswith('capabilities/src/'):
        return {'capabilities', 'app', 'device'} if rest.startswith('src/main/') else {'capabilities'}
    if path.startswith('app/src/test/'):
        return {'unit-compile'}
    if path.startswith(('app/src/main/', 'app/src/github/')):
        kind = path.split('/')[3]
        if kind in {'res', 'AndroidManifest.xml'}:
            return {'resources'}
        if kind == 'assets':
            return {'assets'}
        # Android tests also consume production APIs; verify doesn't compile them.
        return {'app', 'device'}
    for prefix, scope in (('core/model/src/', 'model'), ('core/runtime/src/', 'runtime'),
                          ('ai/engine/src/', 'engine'), ('ai/src/', 'protocol')):
        if path.startswith(prefix):
            return {scope}
    if root in LIBRARIES:
        module = {f'lib:{root}'}
        return module if rest.startswith('src/') else module | {'wide'}
    # Build logic, dependencies, unrecognised paths: broaden without running experiments.
    return {'wide'}


def git(*args):
    return subprocess.check_output(['git', *args])


def changed_paths(base):
    # Keep both sides of moves, and don't let a working edit mask a staged change.
    diff = ('diff', '--name-only', '--no-renames', '-z')
    for args in [(*diff, base, 'HEAD', '--'), (*diff, '--cached', '--'), (*diff, '--'),
                 ('ls-files', '--others', '--exclude-standard', '-z')]:
        for path in git(*args).split(b'\0'):
            if path:
                yield os.fsdecode(path)


def main():
    ref = os.environ.get('FAST_CHECK_BASE', 'origin/main')
    try:
        base = git('merge-base', '--', ref, 'HEAD').decode().strip()
    except subprocess.CalledProcessError:
        sys.exit(f'Cannot determine pre-push base from {ref}. Set FAST_CHECK_BASE to the last verified commit.')
    chosen = set()
    paths = set(changed_paths(base))
    for path in paths:
        chosen.update(scopes(path))
        if path.endswith('.kt'):
            chosen.add('nav')
    print(f'==> pre-push: {ref} ({base[:10]}) + local changes, {len(paths)} paths', file=sys.stderr)
    print(base, *sorted(chosen))


if __name__ == '__main__':
    main()
