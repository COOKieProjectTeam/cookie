"""Disposable development CA. Refuse to replace an existing key set."""
from pathlib import Path
import os
import shutil
import subprocess

folder = Path('.cache/recipe')
folder.mkdir(mode=0o700, parents=True, exist_ok=False)
os.chdir(folder)
openssl = shutil.which('openssl') or r'C:\Program Files\Git\usr\bin\openssl.exe'


def run(*args):
    subprocess.run([openssl, *args], check=True)


run('req', '-new', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
    '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign,cRLSign',
    '-nodes', '-days', '7', '-subj', '/CN=Recipe development CA', '-keyout', 'ca.key', '-out', 'ca.pem')
for name in ['editor-a', 'editor-b', 'server']:
    run('req', '-new', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes',
        '-keyout', name+'.key', '-subj', '/CN='+name, '-out', name+'.csr')
    Path('extensions').write_text('extendedKeyUsage=serverAuth\nsubjectAltName=DNS:localhost,IP:127.0.0.1\n'
                                  if name == 'server' else 'extendedKeyUsage=clientAuth\n')
    run('x509', '-req', '-in', name+'.csr', '-CA', 'ca.pem', '-CAkey', 'ca.key', '-CAcreateserial',
        '-days', '7', '-extfile', 'extensions', '-out', name+'.pem')
