"""Windows local verification only. Run with the sibling auth project's venv after bootJar."""
from contextlib import ExitStack
import json
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import traceback
import uuid

import psycopg
from psycopg import sql
import requests

PAYMENT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PAYMENT.parent / "jjs-auth-server"))
from local import DB_PORT, ROOT, child_env, credentials, database, keycloak, provision
from verify import Probe, ISSUER, check, session


def stop(process):
    if process.poll() is None:
        process.terminate()
        process.wait(timeout=20)


def main():
    jar, = [p for p in (PAYMENT / "build/libs").glob("*.jar") if not p.name.endswith("-plain.jar")]
    for port in (18080, DB_PORT, 18086):
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            sock.bind(("127.0.0.1", port))
    with tempfile.TemporaryDirectory(dir=ROOT, prefix="reads-test-") as tmp, ExitStack() as stack:
        folder = Path(tmp)
        values = credentials(folder)
        check(stack.enter_context(database(folder, values)), "fresh database")
        password = secrets.token_urlsafe(36)
        with psycopg.connect(host="127.0.0.1", port=DB_PORT, user="local_admin", password=values["db"],
                             dbname="postgres", autocommit=True, connect_timeout=5) as db:
            check(Path(db.execute("show data_directory").fetchone()[0]).samefile(folder / "db"), "isolated")
            db.execute(sql.SQL("CREATE ROLE jjs_mock LOGIN PASSWORD {}").format(sql.Literal(password)))
            db.execute("CREATE DATABASE jjs_payment_mock OWNER jjs_mock")
        with keycloak(values, True) as http:
            admin = provision(http, "jjs-test", values)
            clients = {}
            for project in ("game", "shop"):
                worker = project + "-worker"
                item, = admin("GET", "/clients?clientId=" + worker, 200).json()
                subject = admin("GET", "/clients/" + item["id"] + "/service-account-user", 200).json()["id"]
                clients[worker] = dict(project=project, purpose="WORKER", workerSubject=subject)
                clients[project + "-web"] = dict(project=project, purpose="CUSTOMER")
            config = dict(enabled=True, issuer=ISSUER, clients=clients)
            env = child_env() | {
                "JJS_MOCK_DB_URL": f"jdbc:postgresql://127.0.0.1:{DB_PORT}/jjs_payment_mock",
                "JJS_MOCK_DB_PASSWORD": password,
                "PAYMENTS_V1_SECURITY_SECRET": values["payment-api"],
                "SPRING_APPLICATION_JSON": json.dumps({"payments.v1.security": config}),
            }
            process = subprocess.Popen(["java", "-XX:TieredStopAtLevel=1", "-jar", str(jar),
                                        "--spring.profiles.active=mock", "--server.address=127.0.0.1",
                                        "--server.port=18086"], cwd=folder, env=env,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            stack.callback(stop, process)
            client = stack.enter_context(session())
            base = "http://127.0.0.1:18086"
            deadline = time.monotonic() + 100
            while time.monotonic() < deadline:
                check(process.poll() is None, "startup")
                try:
                    if client.get(base + "/api/checkout", timeout=5, allow_redirects=False).status_code == 200:
                        break
                except requests.ConnectionError:
                    pass
                time.sleep(.4)
            else:
                raise TimeoutError()
            print("PASS disposable payment app and Keycloak started")

            def expect(route, token, code):
                response = client.get(base + "/v1/" + route + "/" + str(uuid.uuid4()),
                                      headers={"Authorization": "Bearer " + token} if token else {},
                                      timeout=12, allow_redirects=False)
                if response.status_code != code:
                    print("Unexpected status", route, response.status_code, "expected", code)
                check(response.status_code == code, "status")
                check(response.headers.get("Cache-Control") == "no-store", "cache")
                if code != 404:
                    body = response.json()
                    check(body["traceId"] == response.headers["X-Trace-Id"], "trace")
                    check(body["code"] == {401:"UNAUTHENTICATED", 403:"FORBIDDEN", 503:"UNAVAILABLE"}[code], "code")

            expect("payments", "", 401)
            probe = Probe(values)
            users = probe.pair()
            for project in ("game", "shop"):
                raw, delegated, _ = users[project + "-web"]
                # Valid callers reach MVC. No real transaction controller has been installed yet.
                expect("payments", delegated, 404)
                expect("events", delegated, 403)
                expect("payments", raw["id_token"], 401)
                expect("payments", raw["access_token"], 401)
                worker = probe.grant(project + "-worker", "client_credentials")["access_token"]
                expect("events", worker, 404)
                expect("payments", worker, 403)
                print("PASS", project, "delegated and worker reads, cross-purpose and raw token rejection")
            admin("POST", "/users/" + users["game-web"][2]["sub"] + "/logout", 204)
            for _, token, _ in users.values():
                expect("payments", token, 401)
            print("PASS revoked sessions")
            live = probe.grant("game-worker", "client_credentials")["access_token"]
            expect("events", live, 404)
        expect("events", live, 503)
        print("PASS Keycloak unavailable")
        with psycopg.connect(host="127.0.0.1", port=DB_PORT, user="jjs_mock", password=password,
                             dbname="jjs_payment_mock", connect_timeout=5) as db:
            for table in ("payment_mock.payments", "payment_mock.payment_events", "mock_pg.requests"):
                check(db.execute("SELECT count(*) FROM " + table).fetchone()[0] == 0, "side effects")
        print("PASS payments, history and mock PG requests all zero")
    print("PASS stopped and cleaned temporary services")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        for frame in traceback.extract_tb(exc.__traceback__):
            print(Path(frame.filename).name, frame.name, frame.lineno)
        print("FAIL", type(exc).__name__)
        raise SystemExit(1) from None
