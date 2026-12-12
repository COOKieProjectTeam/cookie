"""Local recipe editor. TLS verification is mandatory, including for development."""
import argparse
import base64
import getpass
import http.client
import json
from pathlib import Path
import ssl
import uuid


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('action', choices=['import', 'report', 'review', 'publish', 'request'])
    parser.add_argument('--profile', required=True, choices=['editor-a', 'editor-b'])
    parser.add_argument('--directory', type=Path, default=Path('.cache/recipe'))
    parser.add_argument('--file', '--review-file', type=Path)
    parser.add_argument('--batch-id', type=uuid.UUID)
    parser.add_argument('--key', type=uuid.UUID, default=uuid.uuid4())
    parser.add_argument('--version', type=int)
    parser.add_argument('--path')
    parser.add_argument('--port', type=int, default=8089)
    parser.add_argument('--method', choices=['GET', 'POST', 'PUT'], default='GET')
    args = parser.parse_args()
    folder = args.directory
    context = ssl.create_default_context(cafile=str(folder/'ca.pem'))
    context.load_cert_chain(folder/(args.profile+'.pem'), folder/(args.profile+'.key'))
    routes = {'import': ('POST', 'imports'), 'report': ('GET', f'imports/{args.batch_id}'),
              'publish': ('POST', 'publications'), 'review': ('POST', f'recipes/{args.path}/draft/review')}
    method, path = routes.get(args.action, (args.method, args.path))
    data = json.loads(args.file.read_bytes()) if args.file else None
    if args.action == 'import' and data and 'items' not in data:
        data = dict(formatVersion=1, items=[dict(expectedEditVersion=args.version or 0, document=data)])
    password = getpass.getpass('Operator password: ')
    auth = base64.b64encode(f'{args.profile}:{password}'.encode()).decode()
    headers = {'Authorization': 'Basic '+auth, 'Content-Type': 'application/json'}
    if method != 'GET':
        headers['Idempotency-Key'] = str(args.key)
        print('Idempotency-Key', args.key, file=__import__('sys').stderr)
    if args.version is not None:
        if args.version:
            headers['If-Match'] = f'"{args.version}"'
        else:
            headers['If-None-Match'] = '*'
    conn = http.client.HTTPSConnection('localhost', args.port, context=context, timeout=30)
    conn.request(method, '/operator/v1/'+path, json.dumps(data).encode() if data else None, headers)
    response = conn.getresponse()
    print(json.dumps(json.load(response), ensure_ascii=False, indent=2))
    if response.status >= 300:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
