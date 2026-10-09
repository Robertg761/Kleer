#!/usr/bin/env python3
"""Provision the verified, workspace-local Arch ARM Android compilation tools."""
import hashlib
import json
import os
import pathlib
import platform
import shutil
import stat
import subprocess
import tarfile
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
BASE = pathlib.Path(os.environ.get('KLEER_TOOLCHAINS', ROOT / '.toolchains'))


def run(*args, **kwargs):
    subprocess.run(args, check=True, **kwargs)


def zip_destination(destination, name):
    """Validate archive paths and create parents without following installed links."""
    destination = pathlib.Path(destination).absolute()
    for parent in (destination, *destination.parents):
        if parent.is_symlink():
            raise ValueError(f'Archive destination contains a symlink: {parent}')
    destination.mkdir(parents=True, exist_ok=True)
    member = pathlib.PurePosixPath(name)
    if member.is_absolute() or '..' in member.parts or not member.parts:
        raise ValueError(f'Unsafe archive member: {name}')
    parent = destination
    for part in member.parts[:-1]:
        parent = parent / part
        if parent.is_symlink():
            raise ValueError(f'Archive parent is a symlink: {parent}')
        parent.mkdir(exist_ok=True)
    return destination.joinpath(*member.parts)


def extract_zip_entry(source, entry, destination, name=None):
    target = zip_destination(destination, name or entry.filename)
    mode = entry.external_attr >> 16
    if entry.is_dir():
        if target.is_symlink():
            raise ValueError(f'Archive directory is a symlink: {target}')
        target.mkdir(exist_ok=True)
        if mode:
            target.chmod(mode & 0o777)
        return
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        pending = pathlib.Path(tmp) / 'entry'
        if stat.S_ISLNK(mode):
            link = source.read(entry).decode('utf-8')
            try:
                if pathlib.PurePosixPath(link).is_absolute() or not link:
                    raise ValueError('Absolute or empty symlink')
                (target.parent / link).resolve().relative_to(pathlib.Path(destination).resolve())
            except (ValueError, RuntimeError) as error:
                raise ValueError(f'Unsafe archive symlink: {entry.filename} -> {link}') from error
            pending.symlink_to(link)
        else:
            with source.open(entry) as stream, pending.open('wb') as output:
                shutil.copyfileobj(stream, output)
            if mode:
                pending.chmod(mode & 0o777)
        # Replace a leaf symlink itself; never write/chmod through its target.
        os.replace(pending, target)


def extract_zip(archive, destination):
    with zipfile.ZipFile(archive) as source:
        for entry in source.infolist():
            extract_zip_entry(source, entry, destination)


def install_ndk_strip(base):
    """Preserve Google's tools and use native LLVM for Android ELF debug metadata."""
    relative_bin = pathlib.Path('android-sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin')
    strip = zip_destination(base, (relative_bin / 'llvm-strip').as_posix())
    originals = strip.parent / '.kleer-original'
    with zipfile.ZipFile(base / 'downloads/ndk.zip') as archive:
        for name in ('llvm-objcopy', 'llvm-strip'):
            entry = archive.getinfo('android-ndk-r27c/toolchains/llvm/prebuilt/linux-x86_64/bin/' + name)
            extract_zip_entry(archive, entry, originals, name)
    for name in ('llvm-objcopy', 'llvm-strip'):
        with tempfile.TemporaryDirectory(dir=strip.parent) as tmp:
            pending = pathlib.Path(tmp) / name
            pending.symlink_to('/usr/bin/' + name)
            os.replace(pending, strip.parent / name)


def install_sdk_aapt(base):
    """Wrap UTP's absolute SDK aapt path, retaining the checksum-verified binary."""
    build_tools = base / 'android-sdk/build-tools/35.0.0'
    # Read the pinned archive on every replay rather than trusting an old install.
    # Keep the binary adjacent to lib64 so its upstream $ORIGIN RUNPATH works.
    with zipfile.ZipFile(base / 'downloads/build-tools.zip') as archive:
        entry = archive.getinfo('android-15/aapt')
        with tempfile.TemporaryDirectory(dir=build_tools) as tmp:
            original = pathlib.Path(tmp) / 'aapt.x86_64'
            original.write_bytes(archive.read(entry))
            original.chmod((entry.external_attr >> 16) & 0o777)
            os.replace(original, build_tools / 'aapt.x86_64')
            wrapper = pathlib.Path(tmp) / 'aapt'
            wrapper.symlink_to(os.path.relpath(ROOT / 'scripts/android-x86-tool.sh', build_tools))
            os.replace(wrapper, build_tools / 'aapt')


def main():
    if platform.machine() != 'aarch64' or platform.system() != 'Linux':
        raise SystemExit('This bootstrap is pinned to Linux aarch64. See docs/building.md.')
    for command in ('curl', 'ar', 'tar', 'clang', 'llvm-ar', 'llvm-readelf', 'llvm-strip', 'llvm-objcopy'):
        if not shutil.which(command):
            raise SystemExit(f'Missing host prerequisite: {command}')
    manifest = json.loads((ROOT / 'scripts/toolchain-downloads.json').read_text())
    downloads = BASE / 'downloads'
    downloads.mkdir(parents=True, exist_ok=True)
    for name, metadata in manifest.items():
        destination = downloads / name
        if not destination.exists():
            pending = destination.with_suffix(destination.suffix + '.part')
            run('curl', '-fL', '--retry', '3', metadata['url'], '-o', str(pending))
            pending.rename(destination)
        with destination.open('rb') as stream:
            actual = hashlib.file_digest(stream, 'sha256').hexdigest()
        if actual != metadata['sha256']:
            raise SystemExit(f'Checksum mismatch: {destination}; remove and retry.')
        print(f'Verified {name}', flush=True)
    for name in ('qemu.tar.xz', 'capstone.tar.xz', 'android-tools.tar.xz'):
        with tempfile.TemporaryDirectory(dir=BASE) as tmp:
            with tarfile.open(downloads / name) as archive:
                archive.extractall(tmp, filter='tar')
            for source in sorted(pathlib.Path(tmp).rglob('*'), key=lambda p: len(p.parts)):
                destination = BASE / 'host' / source.relative_to(tmp)
                if source.is_dir() and not source.is_symlink():
                    destination.mkdir(parents=True, exist_ok=True)
                else:
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    os.replace(source, destination)
    if not (BASE / 'jdk/bin/java').exists():
        with tempfile.TemporaryDirectory(dir=BASE) as tmp:
            with tarfile.open(downloads / 'jdk.tar.gz') as archive:
                archive.extractall(tmp, filter='tar')
            shutil.move(str(next(pathlib.Path(tmp).iterdir())), BASE / 'jdk')
    packages = (
        ('ndk.zip', 'android-ndk-r27c', 'ndk/27.2.12479018'),
        ('platform.zip', 'android-35', 'platforms/android-35'),
        ('build-tools.zip', 'android-15', 'build-tools/35.0.0'),
    )
    for name, source, target in packages:
        destination = BASE / 'android-sdk' / target
        if not destination.exists():
            with tempfile.TemporaryDirectory(dir=BASE) as tmp:
                extract_zip(downloads / name, pathlib.Path(tmp))
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.move(str(pathlib.Path(tmp) / source), destination)
    x86 = BASE / 'x86-root'
    x86.mkdir(exist_ok=True)
    for name in ('libc6', 'libstdc++6', 'libgcc-s1', 'zlib1g'):
        with tempfile.TemporaryFile() as content:
            run('ar', 'p', str(downloads / (name + '.deb')), 'data.tar.xz', stdout=content)
            content.seek(0)
            with tarfile.open(fileobj=content, mode='r:xz') as archive:
                archive.extractall(x86, filter='tar')
    loader = x86 / 'lib64/ld-linux-x86-64.so.2'
    loader.unlink(missing_ok=True)
    loader.symlink_to('../lib/x86_64-linux-gnu/ld-linux-x86-64.so.2')
    installer = downloads / 'rustup-init'
    installer.chmod(0o755)
    env = {**os.environ, 'CARGO_HOME': str(BASE / 'cargo'), 'RUSTUP_HOME': str(BASE / 'rustup')}
    rust_lib = BASE / 'rustup/toolchains/1.85.1-aarch64-unknown-linux-gnu/lib/rustlib'
    targets = ('aarch64-linux-android', 'armv7-linux-androideabi', 'x86_64-linux-android')
    if not (BASE / 'cargo/bin/rustc').exists() or not all((rust_lib / target / 'lib').is_dir() for target in targets):
        run(str(installer), '-y', '--no-modify-path', '--profile', 'minimal', '--default-toolchain', '1.85.1',
            '--target', ','.join(targets), env=env)
    bin_dir = BASE / 'bin'
    bin_dir.mkdir(exist_ok=True)
    links = {
        'ld.lld': BASE / 'rustup/toolchains/1.85.1-aarch64-unknown-linux-gnu/lib/rustlib/aarch64-unknown-linux-gnu/bin/rust-lld',
        'adb': BASE / 'host/usr/bin/adb',
        **{name + '-clang': ROOT / 'scripts/android-clang.sh' for name in (
            'aarch64-linux-android28', 'armv7a-linux-androideabi28', 'x86_64-linux-android28')},
        **{name: ROOT / 'scripts/android-x86-tool.sh' for name in ('aapt2', 'zipalign')},
    }
    for name, target in links.items():
        link = bin_dir / name
        link.unlink(missing_ok=True)
        link.symlink_to(os.path.relpath(target, bin_dir))
    install_sdk_aapt(BASE)
    install_ndk_strip(BASE)
    platform_tools = BASE / 'android-sdk/platform-tools'
    platform_tools.mkdir(parents=True, exist_ok=True)
    adb = platform_tools / 'adb'
    adb.unlink(missing_ok=True)
    adb.symlink_to(os.path.relpath(BASE / 'host/usr/bin/adb', platform_tools))
    (platform_tools / 'source.properties').write_text('Pkg.Desc=Android SDK Platform-Tools (Arch Linux ARM native adb)\nPkg.Revision=37.0.0\n')
    run(str(ROOT / 'scripts/android-build.sh'), 'doctor')


if __name__ == '__main__':
    main()
