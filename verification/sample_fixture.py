"""Payment-owned disposable HTTPS server for the sibling samples. It registers projects but no payments."""
import base64
import json
from pathlib import Path
import secrets
import subprocess
import time
from uuid import UUID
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


def prepare(stack, folder, values, issuer, origins, toss=None):
    """Uses the mock PG unless toss is given: dict(keys=<settings file outside the repositories>) for the Toss test
    server, or dict(fake=<local https address>,client=...,secret=...) for a local double."""
    profile = "toss-test" if toss else "mock"
    pg_role, pg_database = ("jjs_toss_test","jjs_payment_toss_test") if toss else ("jjs_mock","jjs_payment_mock")
    jar, = [p for p in (REPO/"build/libs").glob("*.jar") if not p.name.endswith("-plain.jar")]
    credentials = {name:secrets.token_urlsafe(36) for name in (pg_role,"jjs_v1_owner","jjs_v1_reader","jjs_v1_creator","jjs_v1_approver","jjs_v1_canceler","jjs_v1_deliverer","jjs_v1_recoverer","jjs_v1_closer","jjs_v1_alerter")}

    def connect(role, dbname):
        password = values["db"] if role=="local_admin" else credentials[role]
        conn = psycopg.connect(host="127.0.0.1",port=DB_PORT,user=role,password=password,
                               dbname=dbname,autocommit=True,connect_timeout=5)
        return stack.enter_context(conn)

    admin = connect("local_admin","postgres")
    check(Path(admin.execute("SHOW data_directory").fetchone()[0]).samefile(folder/"db"),"disposable only")
    for role,secret in credentials.items():
        admin.execute(sql.SQL("CREATE ROLE {} LOGIN PASSWORD {}").format(sql.Identifier(role),sql.Literal(secret)))
    admin.execute(sql.SQL("CREATE DATABASE {} OWNER {}").format(sql.Identifier(pg_database),sql.Identifier(pg_role)))
    admin.execute("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner")
    keys = {name:random_key() for name in ("creation","approval","sealing")}
    urls = {k:v+"/internal/v1/orders/verify" for k,v in origins.items()}
    config = {
        "payments.v1.security":dict(enabled=True,issuer=issuer),
        "payments.v1.database":{"enabled":True,"url":f"jdbc:postgresql://127.0.0.1:{DB_PORT}/jjs_payment_v1",
            "owner-password":credentials["jjs_v1_owner"],"reader-password":credentials["jjs_v1_reader"],
            "creator-password":credentials["jjs_v1_creator"],"approver-password":credentials["jjs_v1_approver"],
            "canceler-password":credentials["jjs_v1_canceler"],
            "deliverer-password":credentials["jjs_v1_deliverer"],
            "recoverer-password":credentials["jjs_v1_recoverer"],"closer-password":credentials["jjs_v1_closer"],
            "alerter-password":credentials["jjs_v1_alerter"]},
        "payments.v1.cancellation":{"enabled":True},
        "payments.v1.delivery":{"enabled":True,"targets":{
            "["+name.upper()+"]":dict(url=origin+"/internal/v1/payment-events",client="payment-to-"+name,
                audience=name+"-events",credentialRef=name+"-delivery",secret=values["payment-to-"+name])
            for name,origin in origins.items()}},
        "payments.v1.creation":{"enabled":True,"digest-secret":keys["creation"]},
        "payments.v1.approval":{"enabled":True,"digest-secret":keys["approval"],"key-secret":keys["sealing"]},
        "server.ssl":{"certificate":(folder/"lab.pem").as_uri(),"certificate-private-key":(folder/"private.pem").as_uri()},
        "payments.v1.orders":{"["+name.upper()+"]":dict(url=url,client="payment-check-"+name,
            audience=name+"-orders",credentialRef=name+"-ref",secret=values["payment-check-"+name])
            for name,url in urls.items()}}
    prefix = "JJS_TOSS_TEST_" if toss else "JJS_MOCK_"
    env = child_env() | {prefix+"DB_URL":f"jdbc:postgresql://127.0.0.1:{DB_PORT}/{pg_database}",prefix+"DB_USER":pg_role,
                         prefix+"DB_PASSWORD":credentials[pg_role],"PAYMENTS_V1_SECURITY_SECRET":values["payment-api"],
                         "SPRING_APPLICATION_JSON":json.dumps(config)}
    program, extra = ["-jar",str(jar)], []
    if toss and "fake" in toss:
        # A test-only entry point replaces the Toss address. The application itself has no setting for it.
        env |= {"JJS_TOSS_TEST_CLIENT_KEY":toss["client"],"JJS_TOSS_TEST_SECRET_KEY":toss["secret"]}
        program = ["-Dfake.toss="+toss["fake"],"-Dloader.path="+str(REPO/"build/classes/java/test"),
                   "-Dloader.main=dev.jjs.payment.FakeTossApplication","-cp",str(jar),
                   "org.springframework.boot.loader.launch.PropertiesLauncher"]
    elif toss:
        check(Path(toss["keys"]).is_file(),"Toss test settings file")
        extra = ["--spring.config.additional-location="+Path(toss["keys"]).as_uri()]
    http = stack.enter_context(requests.Session())
    http.trust_env = False
    http.verify = str(folder/"lab.pem")
    running = []
    log = folder/"payments.log"  # disposable like the folder, kept only to be searched for secrets

    def halt():
        while running:
            stop(running.pop())

    def launch(lose_reply=False, lose_cancel=False, max_auth_age="5m", recover=bool(toss), resend=False, close=False, alerts=None, stale=None):
        """With Toss the automatic lookup is on and waits the usual 90 seconds.
        Losing the reply still leaves the mock PG's own decision recorded. Recovery starts after 1 second here.
        alerts is the address of a local fake receiver and of its signal. It is checked every second here."""
        halt()
        watch = dict(zip(("PAYMENTS_V1_ALERTS_URL","PAYMENTS_V1_ALERTS_SIGNAL_URL"),alerts)) | {
            "PAYMENTS_V1_ALERTS_ENABLED":"true","PAYMENTS_V1_ALERTS_EVERY":"1s"} if alerts else {}
        with log.open("ab") as output:
            proc = subprocess.Popen(["java","-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
                                     "-Djavax.net.ssl.trustStore="+str(folder/"trust.p12"),
                                     *program,"--spring.profiles.active="+profile,"--server.port=18086",
                                     "--server.address=127.0.0.1",
                                     "--payments.mock.lose-confirm-response="+str(lose_reply).lower(),
                                     "--payments.mock.lose-cancel-response="+str(lose_cancel).lower(),
                                     "--payments.v1.cancellation.max-auth-age="+max_auth_age,
                                     "--payments.v1.recovery.enabled="+str(recover).lower(),
                                     "--payments.v1.recovery.resend-cancellations="+str(resend).lower(),
                                     "--payments.v1.closure.enabled="+str(close).lower(),
                                     "--payments.v1.security.operator-acr=mfa",
                                     "--payments.stale-after="+(stale or ("1s" if recover and not toss else "90s")),*extra],env=env | watch,cwd=folder,
                                    stdout=output,stderr=subprocess.STDOUT)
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
    worker_subjects = "CASE project_id " + " ".join(
        f"WHEN '{name.upper()}' THEN '{UUID(values[name+'-worker-sub'])}'" for name in ("game","shop")) + " END"
    fixture = fixture.replace("lower(project_id) || '-machine'",worker_subjects)
    if toss:
        fixture = fixture.replace("'MOCK'","'TOSS'")
    with db.transaction():
        db.execute(fixture)
        db.execute("""INSERT INTO clients(client_id,project_id,issuer,azp,purpose,audience,enabled,credential_ref)
                      SELECT gen_random_uuid(),project_id,issuer,'payment-to-'||lower(project_id),'DELIVERY',
                             lower(project_id)||'-events',true,lower(project_id)||'-delivery'
                      FROM clients WHERE purpose='WORKER'""")
        db.execute("""INSERT INTO client_scopes SELECT client_id,project_id,issuer,purpose,'payment-events:deliver'
                      FROM clients WHERE purpose='DELIVERY'""")
    for name,url in urls.items():
        db.execute("UPDATE projects SET verify_url=%s,revision=revision+1 WHERE project_id=%s",(url,name.upper()))
    def enable_delivery():
        with db.transaction():
            for name,origin in origins.items():
                db.execute("""UPDATE projects SET delivery_url=%s,delivery_enabled=true,
                           revision=revision+1 WHERE project_id=%s""",
                           (origin+"/internal/v1/payment-events",name.upper()))

    def redeliver(event):
        command = (REPO/"verification/redeliver.sql").read_text(encoding="utf-8")
        command = command.replace(":'event_id'", "%s")
        return db.execute(command,(UUID(event),)).fetchall()

    mock = None if toss else connect(pg_role,pg_database)

    def totals():
        return [db.execute("SELECT count(*) FROM "+t).fetchone()[0] for t in
                ("payments","payment_history","commands","result_outbox")] + [
                0 if toss else mock.execute("SELECT count(*) FROM mock_pg.requests").fetchone()[0]]

    def pg():
        """What the mock PG saw: approval calls, lookups and distinct approved orders."""
        return tuple(mock.execute("""SELECT count(*) FILTER (WHERE operation='CONFIRM'),
            count(*) FILTER (WHERE operation='LOOKUP'),(SELECT count(*) FROM mock_pg.approvals)
            FROM mock_pg.requests""").fetchone())

    def cancels():
        """Cancellation calls the mock PG received and the full cancellations it carried out."""
        return tuple(mock.execute("""SELECT count(*) FILTER (WHERE operation='CANCEL'),
            (SELECT count(*) FROM mock_pg.cancellations WHERE status='DONE') FROM mock_pg.requests""").fetchone())

    def refuse_cancel():
        """The PG will refuse to cancel every payment approved so far."""
        mock.execute("UPDATE mock_pg.approvals SET reject_cancel=true WHERE status='DONE'")

    def block(operation=None):
        """While blocked, this kind of request fails before the mock PG records anything, as if it never arrived."""
        mock.execute("ALTER TABLE mock_pg.requests DROP CONSTRAINT IF EXISTS unreachable")
        if operation:
            mock.execute(sql.SQL("ALTER TABLE mock_pg.requests ADD CONSTRAINT unreachable CHECK (operation<>{}) NOT VALID")
                         .format(sql.Literal(operation)))

    def cancel_outside(pg_order):
        """Someone cancels in the PG's own console, so no operation of ours is named."""
        done = mock.execute("""UPDATE mock_pg.approvals SET status='CANCELED',balance_amount=0
                               WHERE order_id=%s AND status='DONE'""",(pg_order,))
        check(done.rowcount==1,"canceled outside")

    def add_operator(project, client, subject):
        with db.transaction():
            db.execute("""INSERT INTO clients(client_id,project_id,issuer,azp,purpose,audience,enabled)
                          VALUES (gen_random_uuid(),%s,%s,%s,'OPERATOR','payment-api',true)""",(project,issuer,client))
            db.execute("""INSERT INTO client_scopes SELECT client_id,project_id,issuer,purpose,'payments:close'
                          FROM clients WHERE azp=%s""",(client,))
            db.execute("INSERT INTO operators VALUES (%s,%s,%s,true)",(project,issuer,str(UUID(subject))))

    def age(minutes):
        """Moves open payments and closure records into the past instead of waiting."""
        with db.transaction():
            db.execute("ALTER TABLE commands DISABLE TRIGGER USER")
            db.execute("UPDATE commands SET started_at=started_at-make_interval(mins => %s) WHERE finished_at IS NULL",(minutes,))
            db.execute("ALTER TABLE commands ENABLE TRIGGER USER")
            db.execute("""UPDATE closure_checks SET began_at=began_at-make_interval(mins => %s),
                          recorded_at=recorded_at-make_interval(mins => %s)""",(minutes,minutes))
            db.execute("UPDATE closure_rechecks SET due_at=due_at-make_interval(mins => %s)",(minutes,))
    check(totals()==[0,0,0,0,0],"no prepared payments")
    return totals,db,SimpleNamespace(launch=launch,halt=halt,pg=pg,cancels=cancels,refuse_cancel=refuse_cancel,block=block,cancel_outside=cancel_outside,add_operator=add_operator,age=age,log=log,private=[*credentials.values(),*keys.values()],redeliver=redeliver,enable_delivery=enable_delivery)
