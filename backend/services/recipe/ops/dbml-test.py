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
        if run(['docker','exec',name,'pg_isready','-h','127.0.0.1','-U','postgres'], capture_output=True).returncode == 0:
            break
        time.sleep(1)
    planner = None
    for service in ['recipe', 'meal-planner', 'shopping']:
        out = Path('build') / (service+'.sql')
        out.parent.mkdir(exist_ok=True)
        run([shutil.which('npx.cmd') or shutil.which('npx'), '--yes', '--package=@dbml/cli@13.1.1', 'dbml2sql',
             f'contracts/dbml/{service}.dbml','--postgres','-o',str(out)],check=True)
        run(['docker','exec',name,'createdb','-U','postgres',service],check=True)
        sql = out.read_bytes()
        if service=='meal-planner':
            sql += b'\n'+Path('backend/services/recipe/ops/planner-scenario.sql').read_bytes()
        if service=='shopping':
            assert planner
            sql += b"\n\\set planner_cooks '" + planner + b"'\n"
            sql += Path('contracts/tests/shopping-import.sql').read_bytes()
        run(['docker','exec','-i',name,'psql','-U','postgres','-v','ON_ERROR_STOP=1','-d',service],
            input=sql,check=True)
        if service=='meal-planner':
            # Export allocated cooks, not a row per meal. Only synthetic identifiers,
            # integer quantities and canonical selections cross this test boundary.
            planner = run(['docker','exec',name,'psql','-At','-U','postgres','-d',service,'-c',
                """SELECT jsonb_agg(jsonb_build_object('id',c.planned_cook_id,'plan_id',c.plan_id,'family',c.purchase_family_id,
                    'revision',(SELECT revision FROM plans WHERE plan_id=c.plan_id),
                    'recipe_id',c.recipe_id,'recipe_version',c.recipe_version,'variant_id',c.selection->>'variantId',
                    'selection',c.selection,'requested_servings',c.requested_servings,'purchase_family_id',c.purchase_family_id)
                    ORDER BY c.requested_servings DESC) FROM planned_cooks c
                   JOIN (SELECT planned_cook_id, sum(planned_amount) AS portions FROM plan_items
                         GROUP BY planned_cook_id) a ON c.planned_cook_id=a.planned_cook_id AND a.portions=c.requested_servings"""],
                check=True,capture_output=True).stdout.strip()
            if b"'" in planner or b"\\" in planner:
                raise ValueError("Unexpected escape in synthetic cook fixture")
finally:
    run(['docker','stop',name],check=True)
