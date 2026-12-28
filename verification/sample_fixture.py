"""Payment-owned disposable HTTPS server for the sibling samples. It registers projects but no payments."""
import base64
import json
from pathlib import Path
import secrets
import subprocess
import time
from types import SimpleNamespace

import psycopg
from psycopg import sql
import requests

from local import DB_PORT, child_env
from verify import check

REPO = Path(__file__).resolve().parents[1]
BASE = "https://127.0.0.1:18086"


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        proc.wait(timeout=20)


def random_key():
    return base64.b64encode(secrets.token_bytes(32)).decode()


def prepare(stack, folder, values, issuer, origins):
    jar, = [p for p in (REPO/"build/libs").glob("*.jar") if not p.name.endswith("-plain.jar")]
    credentials = {name:secrets.token_urlsafe(36) for name in ("jjs_mock","jjs_v1_owner","jjs_v1_reader","jjs_v1_creator","jjs_v1_approver")}

    def connect(role, dbname):
        password = values["db"] if role=="local_admin" else credentials[role]
        conn = psycopg.connect(host="127.0.0.1",port=DB_PORT,user=role,password=password,
                               dbname=dbname,autocommit=True,connect_timeout=5)
        return stack.enter_context(conn)

    admin = connect("local_admin","postgres")
    check(Path(admin.execute("SHOW data_directory").fetchone()[0]).samefile(folder/"db"),"disposable only")
    for role,secret in credentials.items():
        admin.execute(sql.SQL("CREATE ROLE {} LOGIN PASSWORD {}").format(sql.Identifier(role),sql.Literal(secret)))
    admin.execute("CREATE DATABASE jjs_payment_mock OWNER jjs_mock")
    admin.execute("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner")
    urls = {k:v+"/internal/v1/orders/verify" for k,v in origins.items()}
    config = {
        "payments.v1.security":dict(enabled=True,issuer=issuer),
        "payments.v1.database":{"enabled":True,"url":f"jdbc:postgresql://127.0.0.1:{DB_PORT}/jjs_payment_v1",
            "owner-password":credentials["jjs_v1_owner"],"reader-password":credentials["jjs_v1_reader"],
            "creator-password":credentials["jjs_v1_creator"],"approver-password":credentials["jjs_v1_approver"]},
        "payments.v1.creation":{"enabled":True,"digest-secret":random_key()},
        "payments.v1.approval":{"enabled":True,"digest-secret":random_key(),"key-secret":random_key()},
        "server.ssl":{"certificate":(folder/"lab.pem").as_uri(),"certificate-private-key":(folder/"private.pem").as_uri()},
        "payments.v1.orders":{"["+name.upper()+"]":dict(url=url,client="payment-check-"+name,
            audience=name+"-orders",credentialRef=name+"-ref",secret=values["payment-check-"+name])
            for name,url in urls.items()}}
    env = child_env() | {"JJS_MOCK_DB_URL":f"jdbc:postgresql://127.0.0.1:{DB_PORT}/jjs_payment_mock",
                         "JJS_MOCK_DB_PASSWORD":credentials["jjs_mock"],"PAYMENTS_V1_SECURITY_SECRET":values["payment-api"],
                         "SPRING_APPLICATION_JSON":json.dumps(config)}
    http = stack.enter_context(requests.Session())
    http.trust_env = False
    http.verify = str(folder/"lab.pem")
    running = []

    def halt():
        while running:
            stop(running.pop())

    def launch(lose_reply=False):
        """Losing the reply still leaves the mock PG's own decision recorded."""
        halt()
        proc = subprocess.Popen(["java","-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
                                 "-Djavax.net.ssl.trustStore="+str(folder/"trust.p12"),
                                 "-jar",str(jar),"--spring.profiles.active=mock","--server.port=18086",
                                 "--server.address=127.0.0.1",
                                 "--payments.mock.lose-confirm-response="+str(lose_reply).lower()],env=env,cwd=folder,
                                stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        running.append(proc)
        for _ in range(150):
            check(proc.poll() is None,"JAR startup")
            try:
                if http.get(BASE+"/api/checkout",timeout=3,allow_redirects=False).status_code==200:
                    return
            except requests.ConnectionError:
                pass
            time.sleep(1)
        raise TimeoutError()

    stack.callback(halt)
    launch()
    db = connect("jjs_v1_owner","jjs_payment_v1")
    fixture = (REPO/"src/test/resources/v1-registry.sql").read_text(encoding="utf-8")
    fixture = fixture.replace("https://id.invalid/realms/test",issuer)
    fixture = fixture.replace("lower(project_id) || suffix",
        "CASE WHEN kind='ORDER_CHECK' THEN 'payment-check-' || lower(project_id) ELSE lower(project_id) || suffix END")
    with db.transaction():
        db.execute(fixture)
    for name,url in urls.items():
        db.execute("UPDATE projects SET verify_url=%s,revision=revision+1 WHERE project_id=%s",(url,name.upper()))
    mock = connect("jjs_mock","jjs_payment_mock")

    def totals():
        return [db.execute("SELECT count(*) FROM "+t).fetchone()[0] for t in
                ("payments","payment_history","commands","result_outbox")] + [
                mock.execute("SELECT count(*) FROM mock_pg.requests").fetchone()[0]]

    def pg():
        """What the mock PG saw: approval calls, lookups and distinct approved orders."""
        return tuple(mock.execute("""SELECT count(*) FILTER (WHERE operation='CONFIRM'),
            count(*) FILTER (WHERE operation='LOOKUP'),(SELECT count(*) FROM mock_pg.approvals)
            FROM mock_pg.requests""").fetchone())
    check(totals()==[0,0,0,0,0],"no prepared payments")
    return totals,db,SimpleNamespace(launch=launch,halt=halt,pg=pg)
