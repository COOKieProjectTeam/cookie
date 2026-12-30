"""Bootstrap an isolated dev overlay. Existing credentials and synthetic Pro snapshots are immutable on retry."""
import base64
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile

os.umask(0o077)
root = Path(".cache/meal-planner")
root.mkdir(parents=True, exist_ok=True, mode=0o700)
generator = Path(__file__).with_name("AssessmentKeys.java").resolve()
os.chdir(root)
openssl = shutil.which("openssl") or r"C:\Program Files\Git\usr\bin\openssl.exe"


def run(*args, capture=False):
    return subprocess.run([openssl, *args], check=True, stdout=subprocess.PIPE if capture else None).stdout


def write(path, data, public=False):
    target = Path(path)
    with target.open("x", encoding="ascii", newline="\n") as f:
        f.write(data)
    if public:
        target.chmod(0o644)


def group(marker, files):
    if Path(marker).exists():
        for path in files:
            if not Path(path).is_file():
                raise SystemExit("Incomplete credentials under .cache/meal-planner. Restore the original set.")
        return
    for name, value in files.items():
        write(name, value)
    write(marker, "ready\n")


def env(**values):
    return "".join(f"{key}={value}\n" for key, value in values.items())


def signing_key(name):
    if Path(name+".jwk").exists():
        if not Path("public/"+name+".json").is_file():
            raise SystemExit("Missing public key. Restore the original credentials.")
        return
    # OpenSSL prime256v1, SEC1 uncompressed point. No private material on stdout or in argv.
    raw = run("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-outform", "DER", capture=True)
    if len(raw) != 121 or raw[:7] != bytes.fromhex("30770201010420") or raw[56] != 4:
        raise SystemExit("Unexpected EC key encoding")

    def encode(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")

    jwk = dict(kty="EC", crv="P-256", kid=name, use="sig", alg="ES256",
               x=encode(raw[57:89]), y=encode(raw[89:121]))
    write(name+".jwk", json.dumps(dict(jwk, d=encode(raw[7:39]))))
    write("public/"+name+".json", json.dumps({"keys": [jwk]}), public=True)


for directory in ("recipe-tokens", "planner-tokens", "nutrition-tokens"):
    Path(directory).mkdir(exist_ok=True, mode=0o700)
Path("public").mkdir(exist_ok=True)
Path("public").chmod(0o755)
for kind in ("grants", "workers", "receipts"):
    signing_key(kind)
subprocess.run(["java", str(generator)], check=True)
health_owner, health_runtime = (secrets.token_urlsafe(36) for _ in range(2))
group("health-provisioned", {
    "health-db.env": env(POSTGRES_PASSWORD=health_owner, HEALTH_RUNTIME=health_runtime),
    "health-migrate.env": env(SPRING_FLYWAY_PASSWORD=health_owner),
    "health.env": env(COOKIE_HEALTH_DATABASE_PASSWORD=health_runtime),
})
if not Path("manifest").exists():
    Path("manifest").mkdir()
    write("manifest/periods.json", "[]\n")

db, app, owner, user, capture, replication, fixture, recipe, migrator = [secrets.token_urlsafe(36) for _ in range(9)]
group("provisioned", {
    "postgres.env": env(POSTGRES_PASSWORD=db, PLANNER_RUNTIME=app, PLANNER_MIGRATOR=migrator),
    "migrate.env": env(SPRING_FLYWAY_PASSWORD=migrator),
    "planner.env": env(COOKIE_MEAL_PLANNER_DATABASE_PASSWORD=app, COOKIE_PLANNER_FIXTURE_CREDENTIAL=fixture),
    "publisher.env": env(COOKIE_MEAL_PLANNER_DATABASE_PASSWORD=app),
    "user-db.env": env(POSTGRES_PASSWORD=owner, USER_RUNTIME=user, USER_CAPTURE=capture, USER_REPLICATION=replication),
    "user-migrate.env": env(SPRING_FLYWAY_PASSWORD=owner, PGPASSWORD=owner),
    "user.env": env(COOKIE_USER_DATABASE_PASSWORD=user),
    "capture.env": env(COOKIE_USER_CAPTURE_PASSWORD=capture, COOKIE_USER_REPLICATION_PASSWORD=replication),
    "planner.secret": fixture, "recipe.secret": recipe,
})
if not Path("server.pem").exists() or subprocess.run(
        [openssl, "x509", "-in", "server.pem", "-checkend", "86400", "-noout"],
        stdout=subprocess.DEVNULL).returncode:
    with tempfile.TemporaryDirectory(dir=".") as name:
        tmp = Path(name)
        run("req", "-new", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
            "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign",
            "-nodes", "-days", "14", "-subj", "/CN=Planner Dev", "-keyout", tmp/"ca.key", "-out", tmp/"ca.pem")
        run("req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
            "-keyout", tmp/"server.key", "-subj", "/CN=planning-tls", "-out", tmp/"server.csr")
        (tmp/"server.ext").write_text("extendedKeyUsage=serverAuth\nsubjectAltName=DNS:planning-tls,DNS:localhost,IP:127.0.0.1\n")
        run("x509", "-req", "-in", tmp/"server.csr", "-CA", tmp/"ca.pem", "-CAkey", tmp/"ca.key", "-CAcreateserial",
            "-days", "14", "-extfile", tmp/"server.ext", "-out", tmp/"server.pem")
        subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "planning", "-file", tmp/"ca.pem",
                        "-keystore", tmp/"trust.p12", "-storetype", "PKCS12", "-storepass", "changeit"], check=True)
        for path in ("server.key", "server.pem", "ca.pem", "trust.p12"):
            (tmp/path).replace(("public/" if path in ("trust.p12", "ca.pem") else "")+path)
        Path("public/trust.p12").chmod(0o644)
        Path("public/ca.pem").chmod(0o644)
