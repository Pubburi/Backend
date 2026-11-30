#!/usr/bin/env python3
"""Create, verify and remove one owned TLS MySQL source rehearsal; never adopt a database."""
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import time
import uuid

from mysql_source_snapshot import ROOT, verify_owned_source


def run(environ):
    label = environ.get("PUBBURI_SOURCE_CI_RUN", "")
    if not re.fullmatch(r"[a-z0-9-]{5,100}", label):
        raise ValueError("source_ci_explicit_run_required")
    recovery_control = None
    if environ.get("PUBBURI_JPA_CI") == "1":
        if not environ.get("PUBBURI_PG_ADMIN_USER") or not environ.get("PUBBURI_PG_ADMIN_PASSWORD"):
            raise ValueError("source_ci_recovery_control_required")
        recovery_control = {"user": environ["PUBBURI_PG_ADMIN_USER"], "password": environ["PUBBURI_PG_ADMIN_PASSWORD"]}
    runtime_environ = {key: value for key, value in environ.items()
                       if key not in ("PUBBURI_PG_ADMIN_USER", "PUBBURI_PG_ADMIN_PASSWORD")}
    parent = ROOT / ".pubburi"
    parent.mkdir(mode=0o700, exist_ok=True)
    directory = parent / ("worker-source-ci-" + str(uuid.uuid4()))
    directory.mkdir(mode=0o700)  # No adoption or overwrite of TLS/credentials/artifacts.
    root_password, password, control_password, store_password = [secrets.token_hex(24) for _ in range(4)]
    database, reader, control = "source_snapshot_ci", "source_reader", "source_control"
    token, window = secrets.token_hex(24), str(uuid.uuid4())
    cid = None
    cleanup_error = None

    def command(args, **kw):
        return subprocess.run(args, capture_output=True, check=True, timeout=kw.pop("timeout", 30), **kw)

    def openssl(*args):
        command(["openssl", *args])

    try:
        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256", "-days", "2", "-subj", "/CN=Pubburi disposable source CA",
                "-keyout", str(directory / "ca.key"), "-out", str(directory / "ca.pem"))
        openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=127.0.0.1",
                "-keyout", str(directory / "server.key"), "-out", str(directory / "server.csr"))
        (directory / "server.ext").write_text("subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\n")
        openssl("x509", "-req", "-sha256", "-days", "2", "-in", str(directory / "server.csr"), "-CA", str(directory / "ca.pem"),
                "-CAkey", str(directory / "ca.key"), "-CAserial", str(directory / "ca.srl"), "-CAcreateserial",
                "-extfile", str(directory / "server.ext"), "-out", str(directory / "server.pem"))
        child = dict(environ, PUBBURI_SOURCE_STOREPASS=store_password)
        java_home = Path(environ["JAVA_HOME"]) if environ.get("JAVA_HOME") else None
        keytool = str(java_home / "bin/keytool") if java_home else "keytool"
        command([keytool, "-importcert", "-noprompt", "-alias", "pubburi-source", "-file", str(directory / "ca.pem"), "-keystore", str(directory / "truststore.p12"),
                 "-storetype", "PKCS12", "-storepass:env", "PUBBURI_SOURCE_STOREPASS"], env=child)
        for file in directory.iterdir():
            file.chmod(0o600)
        # The original API/relay service and its generated /var/lib/mysql/ca.pem are untouched.
        entry = ("mkdir -p /tmp/pubburi-source-tls; cp /source-certs/ca.pem /source-certs/server.pem /source-certs/server.key /tmp/pubburi-source-tls/; "
                 "chown -R mysql:mysql /tmp/pubburi-source-tls; chmod 700 /tmp/pubburi-source-tls; chmod 600 /tmp/pubburi-source-tls/*; "
                 "exec docker-entrypoint.sh mysqld --ssl-ca=/tmp/pubburi-source-tls/ca.pem --ssl-cert=/tmp/pubburi-source-tls/server.pem "
                 "--ssl-key=/tmp/pubburi-source-tls/server.key --require-secure-transport=ON --character-set-server=utf8mb4 --collation-server=utf8mb4_0900_ai_ci")
        created = command(["docker", "create", "--pull=never", "--label", "pubburi.validation=" + label, "--tmpfs", "/var/lib/mysql:rw,nosuid,size=1g",
                 "-e", "MYSQL_ROOT_PASSWORD", "-p", "127.0.0.1::3306", "--mount", "type=bind,src=" + str(directory) + ",dst=/source-certs,readonly",
                 "mysql:8.4", "/bin/bash", "-ec", entry], env=dict(environ, MYSQL_ROOT_PASSWORD=root_password), text=True)
        cid = created.stdout.strip()
        if not re.fullmatch(r"[a-f0-9]{64}", cid):
            raise ValueError("source_ci_container_identity_invalid")
        checkpoint = directory / "owned.json"
        checkpoint.write_text(json.dumps({"container_id": cid, "label": label})); checkpoint.chmod(0o600)
        command(["docker", "start", cid])
        info = json.loads(command(["docker", "inspect", "--type", "container", cid], text=True).stdout)[0]
        ports = info["NetworkSettings"]["Ports"]["3306/tcp"]
        if info["Id"] != cid or info["Config"]["Labels"].get("pubburi.validation") != label or len(ports) != 1 or ports[0]["HostIp"] != "127.0.0.1":
            raise ValueError("source_ci_publication_rejected")
        source = dict(runtime_environ, PUBBURI_SOURCE_URL="jdbc:mysql://127.0.0.1:" + ports[0]["HostPort"] + "/" + database,
            PUBBURI_SOURCE_DB_NAME=database, PUBBURI_SOURCE_CONTAINER_ID=cid, PUBBURI_SOURCE_VALIDATION_LABEL=label,
            PUBBURI_SOURCE_USER=reader, PUBBURI_SOURCE_PASSWORD=password, PUBBURI_SOURCE_TRUSTSTORE=str(directory / "truststore.p12"),
            PUBBURI_SOURCE_TRUSTSTORE_PASSWORD=store_password, PUBBURI_SOURCE_CA=str(directory / "ca.pem"),
            PUBBURI_SOURCE_RUN_TOKEN=token, PUBBURI_SOURCE_WINDOW_UUID=window, PUBBURI_SOURCE_WRITES_STOPPED="1", PUBBURI_SOURCE_DATETIME_ZONE="UTC",
            PUBBURI_SOURCE_SNAPSHOT_DIR=str(directory / "accepted"), PUBBURI_SOURCE_INTEGRATION="1", PUBBURI_SOURCE_MUTATING="1",
            PUBBURI_SOURCE_CONTROL_USER=control, PUBBURI_SOURCE_CONTROL_PASSWORD=control_password)
        verify_owned_source(source)

        def sql(text, timeout=20):
            return command(["docker", "exec", "-i", "-e", "MYSQL_PWD", cid, "mysql", "--protocol=TCP", "-h127.0.0.1", "-uroot", "--connect-timeout=2",
                     "--ssl-mode=VERIFY_IDENTITY", "--ssl-ca=/tmp/pubburi-source-tls/ca.pem", "--default-character-set=utf8mb4", "--batch", "--skip-column-names"],
                     input=text, text=True, env=dict(environ, MYSQL_PWD=root_password), timeout=timeout).stdout.strip()
        end = time.monotonic() + 100
        while True:
            try:
                if sql("SELECT 1", timeout=5) == "1": break
            except (subprocess.SubprocessError, OSError):
                pass
            if time.monotonic() >= end: raise ValueError("source_ci_tcp_tls_readiness_failed")
            time.sleep(.5)
        if sql("SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME NOT IN ('mysql','information_schema','performance_schema','sys')") != "0":
            raise ValueError("source_ci_fresh_database_required")
        if not sql("SELECT @@version").startswith("8.4."):
            raise ValueError("source_ci_version_rejected")
        def bootstrap_review_fixture(name):
            if name not in {database,"source_typed_ci","source_reverse_order_ci"}:
                raise ValueError("source_ci_review_fixture_scope_rejected")
            verify_owned_source(dict(source,PUBBURI_SOURCE_DB_NAME=name,
                PUBBURI_SOURCE_URL=source["PUBBURI_SOURCE_URL"].rsplit("/",1)[0]+"/"+name))
            # CREATE cannot adopt an existing DB; all fixture writes precede its export window.
            sql("SET time_zone='+00:00'; CREATE DATABASE " + name +
                " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; USE " + name + ";\n" +
                (ROOT / "data.sql").read_text(), timeout=40)
            if sql("SELECT COUNT(*) FROM " + name + ".t_comment") != "0":
                raise ValueError("source_ci_bootstrap_contains_sample_reviews")
            reviewed = sql(f"""USE {name};
                SELECT f.product_id, p.name, f.volume_ml, f.source_name, f.source_url, f.taste_known, f.aroma_known
                FROM t_product_feature f JOIN t_product p ON p.id = f.product_id
                ORDER BY f.product_id;
                """)
            expected = (
                "10\t붉은 원숭이\tNULL\t술샘\thttps://sulseam.com/bbs/board.php?bo_table=product2&wr_id=6\t0\t0",
                "31\t추사 40%\tNULL\t예산사과와인\thttps://xn--vf4b19u.com/_wg/import/sub/page_05.html\t0\t0",
                "32\t서울의 밤 25%\tNULL\t더한주류\thttps://www.thehan.kr/product/seoulnight\t0\t0",
                "41\t산토리 올드 위스키\tNULL\t산토리홀딩스\thttps://www.suntory.co.jp/whisky/products/0000000038/0000002351.html\t0\t0",
                "44\t조니워커 블루 750ml\t750\t조니워커\thttps://www.johnniewalker.com/en-us/our-whisky/core-range/johnnie-walker-blue-label\t0\t0",
                "58\t론 자카파 23 750ml\t750\t론 자카파\thttps://www.zacaparum.com/en-us/rums/zacapa-23-centenario\t0\t0",
                "64\t아사히 슈퍼 드라이 생맥주 캔\tNULL\t아사히맥주\thttps://www.asahibeer.co.jp/brand/superdry/namajokkikan/\t0\t0",
                "65\t에비스 캔 500ml\t500\t삿포로맥주\thttps://www.sapporobeer.jp/product/beer/yebisu/\t0\t0",
            )
            if reviewed != "\n".join(expected) or sql("SELECT COUNT(*) FROM " + name + ".t_product_feature_tag") != "0":
                raise ValueError("source_ci_bootstrap_reviewed_product_features_changed")
            # Migration coverage retains authored opinions only in these disposable CI copies.
            sql("USE " + name + "; INSERT INTO t_comment (user_id,product_id,rating,comment) VALUES "
                "('id01',1,4.5,'시원하고 좋아요!'),('id02',2,4.0,'깔끔한 소주'),('id03',5,5.0,'분위기 있을 때 최고');")

        bootstrap_review_fixture(database)
        literal_scope = "`" + database.replace("_", "\\_") + "`.*"
        sql("CREATE USER '" + reader + "'@'%' IDENTIFIED BY '" + password + "' REQUIRE SSL; GRANT SELECT, SHOW VIEW ON " + literal_scope + " TO '" + reader + "'@'%'; "
            "CREATE USER '" + control + "'@'%' IDENTIFIED BY '" + control_password + "' REQUIRE SSL; GRANT SELECT ON " + literal_scope + " TO '" + control + "'@'%'; "
            "GRANT UPDATE,INSERT,ALTER ON " + database + ".t_product TO '" + control + "'@'%'; GRANT UPDATE ON " + database + ".t_user TO '" + control + "'@'%'; "
            "GRANT INSERT,DELETE,ALTER ON " + database + ".t_comment_taste_tag TO '" + control + "'@'%'; "
            "USE " + database + "; CREATE TABLE pubburi_source_snapshot_guard(token VARCHAR(100) PRIMARY KEY,state VARCHAR(16) NOT NULL,window_uuid CHAR(36) NOT NULL); "
            "INSERT INTO pubburi_source_snapshot_guard VALUES ('" + token + "','QUIESCED','" + window + "'); GRANT UPDATE ON " + database + ".pubburi_source_snapshot_guard TO '" + control + "'@'%';")
        # A colliding database proves '_' is a privilege wildcard, not an identifier quote escape.
        shadow = database.replace("_", "a")
        wildcard_reader = "source_wildcard_reader"
        sql("CREATE DATABASE " + shadow + "; CREATE TABLE " + shadow + ".access_canary(value INT NOT NULL); INSERT INTO " + shadow + ".access_canary VALUES (1); "
            "CREATE USER '" + wildcard_reader + "'@'%' IDENTIFIED BY '" + password + "' REQUIRE SSL; GRANT SELECT ON `" + database + "`.* TO '" + wildcard_reader + "'@'%';")
        source["PUBBURI_SOURCE_SHADOW_DB"] = shadow
        source["PUBBURI_SOURCE_WILDCARD_USER"] = wildcard_reader
        # Test logs may contain private fixture data on failure: private only, never CI artifacts/stdout.
        with (directory / "integration.log").open("w") as log:
            result = subprocess.run([str(ROOT / "mvnw"), "--batch-mode", "--no-transfer-progress", "-f", "tools/postgresql-migration/pom.xml",
                "-Dtest=SourceContractTests,SourceIntegrationTests", "test"], cwd=ROOT, env=source, stdout=log, stderr=subprocess.STDOUT, timeout=120)
        if result.returncode:
            raise ValueError("source_ci_integration_failed")
        # The executable wrapper proves container ownership and strips control credentials before export.
        for operation in ("export-source", "validate-source", "validate-source"):
            command(["python3", "scripts/mysql_source_snapshot.py", operation], env=source, cwd=ROOT, timeout=120)
        duplicate = subprocess.run(["python3", "scripts/mysql_source_snapshot.py", "export-source"], env=source, cwd=ROOT, capture_output=True, timeout=30)
        if duplicate.returncode != 2:
            raise ValueError("source_ci_output_reuse_not_rejected")
        imported = False
        if environ.get("PUBBURI_PG_IMPORT_INTEGRATION") == "1":
            from postgresql_schema import verify_owned_postgres
            verify_owned_postgres(environ)
            # A second owned DB separates authored type/state examples from the unmodified source copy.
            typed_database, typed_reader = "source_typed_ci", "source_typed_reader"
            typed_password, typed_token, typed_window = secrets.token_hex(24), secrets.token_hex(24), str(uuid.uuid4())
            bootstrap_review_fixture(typed_database)
            sql("SET time_zone='+00:00'; USE " + typed_database + ";\n" + (ROOT / "tools/postgresql-migration/src/test/resources/source-import-types.sql").read_text())
            typed_scope = "`" + typed_database.replace("_", "\\_") + "`.*"
            sql("CREATE USER '" + typed_reader + "'@'%' IDENTIFIED BY '" + typed_password + "' REQUIRE SSL; GRANT SELECT,SHOW VIEW ON " + typed_scope + " TO '" + typed_reader + "'@'%'; USE " + typed_database + "; CREATE TABLE pubburi_source_snapshot_guard(token VARCHAR(100) PRIMARY KEY,state VARCHAR(16) NOT NULL,window_uuid CHAR(36) NOT NULL); INSERT INTO pubburi_source_snapshot_guard VALUES ('" + typed_token + "','QUIESCED','" + typed_window + "');")
            typed = dict(source, PUBBURI_SOURCE_URL=source["PUBBURI_SOURCE_URL"].rsplit("/", 1)[0] + "/" + typed_database,
                         PUBBURI_SOURCE_DB_NAME=typed_database, PUBBURI_SOURCE_USER=typed_reader, PUBBURI_SOURCE_PASSWORD=typed_password,
                         PUBBURI_SOURCE_RUN_TOKEN=typed_token, PUBBURI_SOURCE_WINDOW_UUID=typed_window,
                         PUBBURI_SOURCE_FORMAT_VERSION="2", PUBBURI_SOURCE_SNAPSHOT_DIR=str(directory / "typed-accepted"))
            command(["python3", "scripts/mysql_source_snapshot.py", "export-source"], env=typed, cwd=ROOT, timeout=120)
            source["PUBBURI_SOURCE_TYPED_SNAPSHOT_DIR"] = typed["PUBBURI_SOURCE_SNAPSHOT_DIR"]
            for key in ('URL','DB_NAME','USER','PASSWORD','RUN_TOKEN','WINDOW_UUID'):
                source['PUBBURI_SOURCE_TYPED_'+key] = typed['PUBBURI_SOURCE_'+key]
            # Clone only the approved common schema. DDL is preparation in a new
            # database, never part of the later atomic data-copy transaction.
            common_tables = tuple(line.split('\t')[0] for line in
                (ROOT / 'tools/postgresql-migration/src/main/resources/source-primary-contract.tsv').read_text().splitlines()) + ('t_comment_taste_tag',)
            if (len(common_tables) != 17 or len(set(common_tables)) != 17
                    or any(not re.fullmatch(r't_[a-z_]+', name) for name in common_tables)):
                raise ValueError('source_ci_common_table_whitelist_rejected')
            common_database, common_writer = 'source_reverse_common_ci', 'source_common_writer'
            common_password, common_token, common_window = secrets.token_hex(24), secrets.token_hex(24), str(uuid.uuid4())
            common_url = source['PUBBURI_SOURCE_URL'].rsplit('/',1)[0]+'/'+common_database
            if common_database in (database,typed_database):
                raise ValueError('source_ci_common_target_is_source')
            verify_owned_source(dict(source,PUBBURI_SOURCE_URL=common_url,PUBBURI_SOURCE_DB_NAME=common_database))
            verify_owned_source(typed)
            ddl = command(['docker','exec','-e','MYSQL_PWD',cid,'mysqldump','--protocol=TCP','-h127.0.0.1',
                '-u'+typed_reader,'--ssl-mode=VERIFY_IDENTITY',
                '--ssl-ca=/tmp/pubburi-source-tls/ca.pem','--default-character-set=utf8mb4',
                '--no-data','--no-tablespaces','--skip-lock-tables','--skip-add-drop-table',
                '--skip-triggers','--set-gtid-purged=OFF',typed_database,*common_tables],
                env=dict(environ,MYSQL_PWD=typed_password),text=True).stdout
            sql("CREATE DATABASE "+common_database+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; USE "+common_database+";\n"+ddl,timeout=40)
            for name in common_tables:
                if sql('SHOW CREATE TABLE '+typed_database+'.'+name) != sql('SHOW CREATE TABLE '+common_database+'.'+name):
                    raise ValueError('source_ci_common_schema_changed')
                if sql('SELECT count(*) FROM '+common_database+'.'+name) != '0':
                    raise ValueError('source_ci_common_target_not_empty')
            sql("USE "+common_database+"; CREATE TABLE pubburi_source_snapshot_guard(token VARCHAR(100) PRIMARY KEY,state VARCHAR(16) NOT NULL,window_uuid CHAR(36) NOT NULL); "
                "INSERT INTO pubburi_source_snapshot_guard VALUES ('"+common_token+"','QUIESCED','"+common_window+"'); "
                "CREATE USER '"+common_writer+"'@'%' IDENTIFIED BY '"+common_password+"' REQUIRE SSL; "
                "GRANT SELECT ON "+common_database+".pubburi_source_snapshot_guard TO '"+common_writer+"'@'%'; "+
                ' '.join("GRANT SELECT,INSERT ON "+common_database+'.'+name+" TO '"+common_writer+"'@'%';" for name in common_tables))
            source.update(PUBBURI_SOURCE_COMMON_URL=common_url,PUBBURI_SOURCE_COMMON_DB_NAME=common_database,
                PUBBURI_SOURCE_COMMON_USER=common_writer,PUBBURI_SOURCE_COMMON_PASSWORD=common_password,
                PUBBURI_SOURCE_COMMON_RUN_TOKEN=common_token,PUBBURI_SOURCE_COMMON_WINDOW_UUID=common_window)
            reverse_database, reverse_writer = "source_reverse_order_ci", "source_reverse_writer"
            reverse_password, reverse_token, reverse_window = secrets.token_hex(24), secrets.token_hex(24), str(uuid.uuid4())
            reverse_url = source["PUBBURI_SOURCE_URL"].rsplit("/", 1)[0] + "/" + reverse_database
            bootstrap_review_fixture(reverse_database)
            order_times_sql = ("SET time_zone='+00:00'; SELECT o_id, CAST(UNIX_TIMESTAMP(order_time) AS DECIMAL(20,6)) FROM "
                               + reverse_database + ".t_order ORDER BY o_id")
            order_times_before = sql(order_times_sql)
            sql("USE " + reverse_database + "; "
                "ALTER TABLE t_order MODIFY COLUMN order_time TIMESTAMP(6) NULL DEFAULT CURRENT_TIMESTAMP(6); "
                "INSERT INTO t_comment_taste_tag(comment_id,tag) SELECT MIN(id),'Authored retained legacy tag' FROM t_comment; "
                "CREATE TABLE pubburi_source_snapshot_guard(token VARCHAR(100) PRIMARY KEY,state VARCHAR(16) NOT NULL,window_uuid CHAR(36) NOT NULL); "
                "INSERT INTO pubburi_source_snapshot_guard VALUES ('" + reverse_token + "','QUIESCED','" + reverse_window + "'); "
                "CREATE USER '" + reverse_writer + "'@'%' IDENTIFIED BY '" + reverse_password + "' REQUIRE SSL; "
                "GRANT SELECT ON " + reverse_database + ".pubburi_source_snapshot_guard TO '" + reverse_writer + "'@'%'; "
                "GRANT SELECT,INSERT ON " + reverse_database + ".t_order TO '" + reverse_writer + "'@'%'; "
                "GRANT SELECT,INSERT ON " + reverse_database + ".t_order_detail TO '" + reverse_writer + "'@'%'; "
                "GRANT SELECT,INSERT ON " + reverse_database + ".t_stamp TO '" + reverse_writer + "'@'%'; "
                "GRANT SELECT,INSERT ON " + reverse_database + ".t_comment TO '" + reverse_writer + "'@'%'; "
                "GRANT SELECT,INSERT ON " + reverse_database + ".t_comment_taste_tag TO '" + reverse_writer + "'@'%'; "
                "GRANT SELECT (id,stamps),UPDATE (stamps) ON " + reverse_database + ".t_user TO '" + reverse_writer + "'@'%';")
            if sql(order_times_sql) != order_times_before:
                raise ValueError("source_ci_reverse_existing_order_time_changed")
            source.update(PUBBURI_SOURCE_REVERSE_URL=reverse_url, PUBBURI_SOURCE_REVERSE_DB_NAME=reverse_database,
                          PUBBURI_SOURCE_REVERSE_USER=reverse_writer, PUBBURI_SOURCE_REVERSE_PASSWORD=reverse_password,
                          PUBBURI_SOURCE_REVERSE_RUN_TOKEN=reverse_token, PUBBURI_SOURCE_REVERSE_WINDOW_UUID=reverse_window)
            with (directory / "import-integration.log").open("w") as log:
                result = subprocess.run([str(ROOT / "mvnw"), "--batch-mode", "--no-transfer-progress", "-f", "tools/postgresql-migration/pom.xml",
                    "-Dtest=SourceImportIntegrationTests,SourceImportTypedIntegrationTests", "test"], cwd=ROOT, env=source, stdout=log, stderr=subprocess.STDOUT, timeout=120)
            if result.returncode:
                raise ValueError("source_ci_postgresql_import_failed")
            imported = True
        jpa = False
        if environ.get("PUBBURI_JPA_CI") == "1":
            from jpa_rehearsal_ci import run as run_jpa
            jpa = run_jpa(source, directory / "accepted", directory, recovery_control=recovery_control)
        return {"status": "passed", "jpa_rehearsal_verified": jpa, "postgresql_import_verified": imported, "source_tables": 16, "tls": "VERIFY_IDENTITY", "reader_only": True,
                "typed_source_version": 2 if imported else None, "typed_source_tables": 17 if imported else None,
                "common_reverse_tables": 17 if imported else None,
                "api_jpa_cutover": False, "source_original_touched": False}
    finally:
        # Diagnostic failures never bypass cleanup; never remove a non-owned container.
        if cid:
            try:
                info = json.loads(command(["docker", "inspect", "--type", "container", cid], text=True).stdout)[0]
                if info["Id"] != cid or info["Config"].get("Labels", {}).get("pubburi.validation") != label:
                    raise ValueError("source_ci_cleanup_ownership_rejected")
                command(["docker", "rm", "-f", cid])
            except Exception as error:
                cleanup_error = error
        if cleanup_error is None:
            shutil.rmtree(directory)
        if cleanup_error:
            raise ValueError("source_ci_cleanup_failed") from None


def main():
    try:
        report = run(os.environ)
        report["owned_container_removed"] = True
        target = ROOT / "target"; target.mkdir(exist_ok=True)
        (target / "source-snapshot-report.json").write_text(json.dumps(report) + "\n")
        print(json.dumps(report)); return 0
    except Exception as error:
        code = str(error) if isinstance(error, ValueError) and re.fullmatch(r"source_[a-z_]{1,80}", str(error)) else "source_ci_rejected"
        print(json.dumps({"status": "failed", "error_code": code})); return 2


if __name__ == "__main__":
    raise SystemExit(main())
