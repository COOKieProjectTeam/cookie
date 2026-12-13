"""Create local, role-specific settings once. A reused volume needs its original credentials."""
import os
from pathlib import Path
import secrets

os.umask(0o077)
folder = Path('.cache/recipe-db')
if not folder.exists():
    folder.mkdir(mode=0o700, parents=True)
    owner, api, operator, provision, cursor = [secrets.token_urlsafe(36) for _ in range(5)]
    values = {
        'postgres': dict(POSTGRES_PASSWORD=owner, RECIPE_APP_PASSWORD=api,
                         RECIPE_OPERATOR_PASSWORD=operator, RECIPE_PROVISION_PASSWORD=provision),
        'migrate': dict(SPRING_FLYWAY_PASSWORD=owner),
        'api': dict(COOKIE_RECIPE_DATABASE_PASSWORD=api, COOKIE_RECIPE_CURSOR_KEY=cursor),
        'operator': dict(COOKIE_RECIPE_DATABASE_PASSWORD=operator),
        'provision': dict(COOKIE_RECIPE_DATABASE_PASSWORD=provision),
    }
    for role, settings in values.items():
        with (folder / f'{role}.env').open('x', encoding='ascii', newline='\n') as stream:
            for name, value in settings.items():
                stream.write(f'{name}={value}\n')
