#!/usr/bin/env python3
"""Prepare a disposable VM below .toolchains; requires the main Kleer bootstrap."""
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[2]
PREFIX = ROOT / '.toolchains/android-runtime'
STATE = PREFIX / 'state'
HOST = PREFIX / 'host'
DOWNLOADS = PREFIX / 'downloads'
if platform.machine() != 'aarch64':
    sys.exit('This runtime bootstrap requires native Linux ARM64.')
for directory in (STATE, HOST, DOWNLOADS):
    directory.mkdir(parents=True, exist_ok=True)
pidfile = STATE / 'vm.pid'
if pidfile.exists():
    try:
        os.kill(int(pidfile.read_text()), 0)
    except ProcessLookupError:
        pass
    else:
        sys.exit('Stop the VM before preparing its toolchain.')
manifest = json.loads(Path(__file__).with_name('downloads.json').read_text())
for name, item in manifest.items():
    filename = {'ubuntu': 'ubuntu.img', 'firmware': 'firmware.deb', 'pycdlib': 'pycdlib.whl'}.get(name, name + '.tar.xz')
    archive = DOWNLOADS / filename
    if not archive.exists():
        subprocess.run(['curl', '-fsSL', '--retry', '2', item['url'], '-o', str(archive)], check=True)
    with archive.open('rb') as stream:
        actual = hashlib.file_digest(stream, 'sha256').hexdigest()
    if actual != item['sha256']:
        sys.exit(f'Checksum mismatch: {archive}. Remove that file to retry.')
    if name == 'ubuntu':
        pass
    elif name == 'firmware':
        data = subprocess.check_output(['ar', 'p', str(archive), 'data.tar.xz'])
        subprocess.run(['tar', '-xJ', '-C', str(HOST)], input=data, check=True)
    elif name == 'pycdlib':
        zipfile.ZipFile(archive).extractall(PREFIX / 'python')
    else:
        subprocess.run(['tar', '-xJf', str(archive), '-C', str(HOST)], check=True)
    print('Verified', name, flush=True)

if not (STATE / 'id_ed25519').exists():
    subprocess.run(['ssh-keygen', '-q', '-t', 'ed25519', '-N', '', '-C', 'kleer-disposable-guest', '-f', str(STATE / 'id_ed25519')], check=True)
sys.path.insert(0, str(PREFIX / 'python'))
import pycdlib
key = (STATE / 'id_ed25519.pub').read_text().strip()
user = '#cloud-config\nusers:\n  - name: ubuntu\n    groups: [sudo]\n    sudo: ALL=(ALL) NOPASSWD:ALL\n    shell: /bin/bash\n    lock_passwd: true\n    ssh_authorized_keys:\n      - ' + key + '\nssh_pwauth: false\ndisable_root: true\npackage_update: false\n'
meta = 'instance-id: kleer-runtime-20261009\nlocal-hostname: kleer-runtime\n'
if not (STATE / 'seed.iso').exists():
    iso = pycdlib.PyCdlib()
    iso.new(interchange_level=3, joliet=3, vol_ident='cidata')
    for name, data in [('user-data', user), ('meta-data', meta)]:
        content = data.encode()
        iso.add_fp(io.BytesIO(content), len(content), iso_path='/' + name.upper().replace('-', '_') + ';1', joliet_path='/' + name)
    iso.write(str(STATE / 'seed.iso'))
    iso.close()
env = dict(os.environ, LD_LIBRARY_PATH=f'{HOST}/usr/lib:{ROOT}/.toolchains/host/usr/lib')
subprocess.run([str(HOST / 'usr/bin/qemu-system-aarch64'), '--version'], env=env, check=True)
if not (STATE / 'ubuntu.qcow2').exists():
    subprocess.run([str(HOST / 'usr/bin/qemu-img'), 'create', '-f', 'qcow2', '-F', 'qcow2', '-b', str(DOWNLOADS / 'ubuntu.img'), str(STATE / 'ubuntu.qcow2'), '16G'], env=env, check=True)
print('Prepared. Check host memory before control.sh start (1536 MiB, 2 vCPU).')
