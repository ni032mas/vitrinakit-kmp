"""Resume an interrupted GitHub Packages release from verifyReleaseArtifacts output."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile


REGISTRY = 'https://maven.pkg.github.com/ni032mas/vitrinakit-kmp/ru/vitrina/'
CHECKSUMS = ('.md5', '.sha1', '.sha256', '.sha512')


def transfer(key, source=None):
    user = os.environ['GITHUB_ACTOR']
    token = os.environ['GITHUB_TOKEN']
    basic = base64.b64encode(f'{user}:{token}'.encode()).decode()
    with tempfile.TemporaryDirectory() as directory:
        body = Path(directory) / 'response'
        args = ['curl', '-q', '--silent', '--show-error', '--max-time', '90',
                '--config', '-', '--write-out', '%{http_code}', '--output', str(body)]
        if source is not None:
            args.extend(['--upload-file', str(source), '-H', 'Content-Type: application/octet-stream'])
        else:
            # Maven downloads redirect to signed storage. curl strips credentials on cross-host redirects.
            args.extend(['--retry', '2', '--location', '--proto-redir', '=https'])
        status = int(subprocess.check_output(
            args + [REGISTRY + key], input=f'header = "Authorization: Basic {basic}"\n'.encode()))
        if status == 404 and source is None:
            return None
        if not 200 <= status < 300:
            raise RuntimeError(f'{key}: HTTP {status}')
        return body.read_bytes() if source is None else None


def coordinates(publication):
    suffix = '-dev' if publication == 'development' else ''
    for module in ('kmp-sdk', 'hosted', 'googleplay', 'rustore'):
        targets = ['', '-android']
        if module in ('kmp-sdk', 'hosted'):
            targets += ['-jvm', '-iosarm64', '-iossimulatorarm64']
        for target in targets:
            yield f'vitrinakit-{module}{target}{suffix}'


def complete_coordinate(files, published, root, version):
    # Native compiler paths in KLIB IR may differ between runners. Never rebuild or
    # augment a complete coordinate; verify the original publication against itself.
    if not all(published[p] is not None for p in files):
        return False
    module = next(p for p in files if p.suffix == '.module')
    component = json.loads(published[module])['component']
    if component['version'] != version or component['group'] != 'ru.vitrina':
        raise ValueError(f'Unexpected module: {module.name}')
    for path in files:
        key = path.relative_to(root).as_posix()
        if path.suffix not in ('.module', '.klib') and path.read_bytes() != published[path]:
            raise ValueError(f'Refusing to overwrite different bytes: {key}')
        expected = hashlib.sha256(published[path]).hexdigest().encode()
        digest = transfer(key + '.sha256')
        if digest is None or digest.strip() != expected:
            raise ValueError(f'Invalid published digest: {key}')
    return True


def plan(root, version, publication):
    if not re.fullmatch(r'\d+\.\d+\.\d+(-rc\.\d+)?', version):
        raise ValueError('Invalid release version')
    missing = []
    existing = 0
    for artifact in coordinates(publication):
        folder = root / artifact / version
        prefix = f'{artifact}-{version}'
        files = [p for p in folder.iterdir() if p.name.startswith(prefix) and p.suffix not in CHECKSUMS]
        if not {'.pom', '.module'} <= {p.suffix for p in files}:
            raise ValueError(f'Incomplete local publication: {artifact}')
        published = {}
        for path in files:
            if not re.fullmatch(r'[a-zA-Z0-9._-]+', path.name) or path.is_symlink():
                raise ValueError(f'Unexpected file: {path.name}')
            published[path] = transfer(path.relative_to(root).as_posix())
        if complete_coordinate(files, published, root, version):
            existing += len(files)
            print(f'{artifact}: complete; preserving original bytes', flush=True)
            continue
        # Artifacts go first so a new coordinate does not advertise an absent binary.
        for path in sorted(files, key=lambda p: (p.suffix in ('.pom', '.module'), p.name)):
            key = path.relative_to(root).as_posix()
            payload = path.read_bytes()
            remote = published[path]
            if remote is None:
                missing.append(path)
            elif remote != payload:
                raise ValueError(f'Refusing to overwrite different bytes: {key}')
            else:
                existing += 1
            for ext in CHECKSUMS:
                checksum = Path(str(path) + ext)
                expected = hashlib.new(ext[1:], payload).hexdigest().encode()
                if checksum.read_bytes().strip() != expected:
                    raise ValueError(f'Invalid local checksum: {key}{ext}')
                present = transfer(key + ext) if remote is not None else None
                if present is None:
                    missing.append(checksum)
                elif present.strip() != expected:
                    raise ValueError(f'Conflicting registry checksum: {key}{ext}')
        print(f'{artifact}: inventory checked', flush=True)
    if not existing:
        raise ValueError('No published files found; use the normal publish workflow')
    return missing


def publish_missing(root, paths):
    for path in paths:
        key = path.relative_to(root).as_posix()
        expected = path.read_bytes()
        present = transfer(key)
        if present is not None:
            # GitHub Packages may generate checksum sidecars when it receives the primary file.
            if path.suffix in CHECKSUMS and present.strip() == expected.strip():
                continue
            raise RuntimeError(f'Concurrent publication: {key}')
        transfer(key, path)
        if transfer(key) != expected:
            raise RuntimeError(f'Read-back mismatch: {key}')
        print(f'Published {key}', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('repository', type=Path)
    parser.add_argument('version')
    parser.add_argument('publication', choices=['development', 'production'])
    parser.add_argument('--upload', action='store_true')
    args = parser.parse_args()
    root = args.repository / 'ru/vitrina'
    missing = plan(root, args.version, args.publication)
    print(f'{len(missing)} files missing', flush=True)
    if args.upload:
        publish_missing(root, missing)


if __name__ == '__main__':
    main()
