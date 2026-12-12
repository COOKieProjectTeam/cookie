"""Check individual data models against an ephemeral PostgreSQL server."""
from pathlib import Path
import shutil
import subprocess
import time
import uuid

name = 'recipe-dbml-' + uuid.uuid4().hex[:12]
run = subprocess.run
run(['docker','run','--rm','-d','--name',name,'--network','none','-e','POSTGRES_HOST_AUTH_METHOD=trust',
     'postgres:18.6-alpine3.24'], check=True)
try:
    for _ in range(60):
        if run(['docker','exec',name,'pg_isready','-U','postgres'], capture_output=True).returncode == 0:
            break
        time.sleep(1)
    for service in ['recipe', 'meal-planner', 'shopping']:
        out = Path('build') / (service+'.sql')
        out.parent.mkdir(exist_ok=True)
        run([shutil.which('npx.cmd') or shutil.which('npx'), '--yes', '--package=@dbml/cli@13.1.1', 'dbml2sql',
             f'contracts/dbml/{service}.dbml','--postgres','-o',str(out)],check=True)
        run(['docker','exec',name,'createdb','-U','postgres',service],check=True)
        sql = out.read_bytes()
        if service=='shopping':
            sql += b'\n'+Path('contracts/tests/shopping-import.sql').read_bytes()
        run(['docker','exec','-i',name,'psql','-U','postgres','-v','ON_ERROR_STOP=1','-d',service],
            input=sql,check=True)
finally:
    run(['docker','stop',name],check=True)
