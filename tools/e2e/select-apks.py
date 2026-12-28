"""Choose one installable APK per package from the two requested Gradle tasks."""

import json
from pathlib import Path
import sys


def select(root, app, abi):
    candidates = {app: [], app + '.test': []}
    for metadata in sorted(root.rglob('output-metadata.json')):
        listing = json.loads(metadata.read_text())
        package = listing['applicationId']
        for entry in listing['elements']:
            path = metadata.parent / entry['outputFile']
            filters = {f['filterType']: f['value'] for f in entry.get('filters', [])}
            print(package, filters, path, file=sys.stderr)
            if package not in candidates or path.suffix != '.apk' or not path.is_file():
                continue
            if not filters or filters == {'ABI': abi}:
                candidates[package].append((bool(filters), path))

    selected = []
    for package, matches in candidates.items():
        exact = [path for specific, path in matches if specific]
        files = exact or [path for _, path in matches]
        if len(files) != 1:
            raise ValueError(f'Expected one {abi} or universal APK for {package}, got {files}')
        selected.append(files[0])
    return selected


if __name__ == '__main__':
    for apk in select(Path(sys.argv[1]), sys.argv[2], sys.argv[3]):
        print(apk)
