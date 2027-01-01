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
    with_db = sys.argv[1:] == ["--database"]
    check(with_db or len(sys.argv)==1, "use --database or no arguments")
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
            if with_db:
                db_keys = {name: secrets.token_urlsafe(36) for name in ("jjs_v1_owner","jjs_v1_reader","jjs_v1_creator","jjs_v1_approver","jjs_v1_canceler","jjs_v1_deliverer","jjs_v1_recoverer","jjs_v1_closer","jjs_v1_alerter")}
                for role, secret in db_keys.items():
                    db.execute(sql.SQL("CREATE ROLE {} LOGIN PASSWORD {}").format(sql.Identifier(role),sql.Literal(secret)))
                db.execute("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner")
        with keycloak(values, True) as http:
            admin = provision(http, "jjs-test", values)
            clients = {}
            for project in ("game", "shop"):
                worker = project + "-worker"
                item, = admin("GET", "/clients?clientId=" + worker, 200).json()
                subject = admin("GET", "/clients/" + item["id"] + "/service-account-user", 200).json()["id"]
                clients[worker] = dict(project=project, purpose="WORKER", workerSubject=subject)
                clients[project + "-web"] = dict(project=project, purpose="CUSTOMER")
            config = {"payments.v1.security": dict(enabled=True, issuer=ISSUER)}
            if with_db:
                config["payments.v1.database"] = {
                    "enabled": True, "url": f"jdbc:postgresql://127.0.0.1:{DB_PORT}/jjs_payment_v1",
                    "owner-password": db_keys["jjs_v1_owner"], "reader-password": db_keys["jjs_v1_reader"],
                }
            else:
                config["payments.v1.security"]["clients"] = clients
            env = child_env() | {
                "JJS_MOCK_DB_URL": f"jdbc:postgresql://127.0.0.1:{DB_PORT}/jjs_payment_mock",
                "JJS_MOCK_DB_PASSWORD": password,
                "PAYMENTS_V1_SECURITY_SECRET": values["payment-api"],
                "SPRING_APPLICATION_JSON": json.dumps(config),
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

            def expect(route, token, code, resource=None):
                response = client.get(base + "/v1/" + route + "/" + str(resource or uuid.uuid4()),
                                      headers={"Authorization": "Bearer " + token} if token else {},
                                      timeout=12, allow_redirects=False)
                if response.status_code != code:
                    print("Unexpected status", route, response.status_code, "expected", code)
                check(response.status_code == code, "status")
                check(response.headers.get("Cache-Control") == "no-store", "cache")
                if code == 200:
                    return response.json()
                if code != 404 or with_db:
                    body = response.json()
                    check(body["traceId"] == response.headers["X-Trace-Id"], "trace")
                    check(body["code"] == {401:"UNAUTHENTICATED", 403:"FORBIDDEN", 404:"NOT_FOUND", 503:"UNAVAILABLE"}[code], "code")

            expect("payments", "", 401)
            probe = Probe(values)
            users = probe.pair()
            if with_db:
                owner = stack.enter_context(psycopg.connect(host="127.0.0.1", port=DB_PORT, user="jjs_v1_owner",
                            password=db_keys["jjs_v1_owner"], dbname="jjs_payment_v1", autocommit=True, connect_timeout=5))
                subject = str(uuid.UUID(users["game-web"][2]["sub"]))
                fixture = "".join((PAYMENT / "src/test/resources" / name).read_text(encoding="utf-8")
                                  for name in ("v1-registry.sql","v1-ownership.sql"))
                fixture = fixture.replace("https://id.invalid/realms/test", ISSUER).replace("'person'", f"'{subject}'")
                # Only disposable service-account subjects are substituted into the fixture.
                for project in ("game","shop"):
                    worker_id = str(uuid.UUID(clients[project+"-worker"]["workerSubject"]))
                    fixture = fixture.replace("lower(project_id) || '-machine'",
                            f"CASE WHEN project_id='{project.upper()}' THEN '{worker_id}' ELSE lower(project_id) || '-machine' END")
                for batch in fixture.split("-- next transaction"):
                    with owner.transaction():
                        owner.execute(batch)
                event_id, game_id = owner.execute("SELECT event_id,payment_id FROM result_outbox").fetchone()
                shop_id, = owner.execute("SELECT payment_id FROM payments WHERE project_id='SHOP'").fetchone()
                check(game_id!=shop_id, "distinct payments")
                delegated = users["game-web"][1]
                expect("payments",delegated,404,shop_id)
                # No project order service is available. Never return a snapshot on local identity alone.
                expect("payments",delegated,503,game_id)
                owner.execute("UPDATE projects SET enabled=false WHERE project_id='GAME'")
                expect("payments",delegated,403,game_id)
                owner.execute("UPDATE projects SET enabled=true WHERE project_id='GAME'")
                owner.execute("UPDATE clients SET enabled=false WHERE azp='game-web'")
                expect("payments",delegated,403,game_id)
                owner.execute("UPDATE clients SET enabled=true WHERE azp='game-web'")
                owner.execute("DELETE FROM client_scopes WHERE project_id='GAME' AND scope='payments:read'")
                expect("payments",delegated,403,game_id)
                owner.execute("""INSERT INTO client_scopes SELECT client_id,project_id,issuer,purpose,'payments:read'
                                 FROM clients WHERE azp='game-web'""")
                expect("payments",delegated,503,game_id)
                print("PASS database identity, fail-closed order lookup and live project, client and scope revocation")
            for project in ("game", "shop"):
                raw, delegated, _ = users[project + "-web"]
                # A fresh random ID never names an existing resource.
                expect("payments", delegated, 404)
                expect("events", delegated, 403)
                expect("payments", raw["id_token"], 401)
                expect("payments", raw["access_token"], 401)
                worker = probe.grant(project + "-worker", "client_credentials")["access_token"]
                expect("events", worker, 404)
                expect("payments", worker, 403)
                if with_db:
                    if project=="game":
                        event = expect("events",worker,200,event_id)
                        check(event["projectId"]=="GAME" and event["paymentId"]==str(game_id)
                              and event["amount"]==10000 and event["eventType"]=="PAYMENT_APPROVED"
                              and len(event)==10, "event projection")
                    else:
                        expect("events",worker,404,event_id)
                print("PASS", project, "delegated and worker reads, cross-purpose and raw token rejection")
            admin("POST", "/users/" + users["game-web"][2]["sub"] + "/logout", 204)
            for _, token, _ in users.values():
                expect("payments", token, 401)
            print("PASS revoked sessions")
            live = probe.grant("game-worker", "client_credentials")["access_token"]
            expect("events", live, 404)
            if with_db:
                for table, count in (("payments",2),("payment_history",4),("commands",3),("result_outbox",1)):
                    check(owner.execute("SELECT count(*) FROM " + table).fetchone()[0]==count,"read only")
                owner.execute("REVOKE SELECT ON clients FROM jjs_v1_reader")
                expect("events",live,503,event_id)
                owner.execute("GRANT SELECT ON clients TO jjs_v1_reader")
                expect("events",live,200,event_id)
                print("PASS project event isolation, unchanged ledger and registry outage")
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
