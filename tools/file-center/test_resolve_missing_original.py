"""离线处置拒绝路径。可选集成组只使用本机临时 MySQL 库和 MinIO 桶。"""
import os
from pathlib import Path
import re
import unittest
from unittest.mock import patch
import uuid

from resolve_missing_original import Blocked, arguments, resolve


def new_id():
    return str(uuid.uuid4())


class OptionsTest(unittest.TestCase):
    def test_preview_by_default(self):
        self.assertFalse(arguments(["--upload-id", new_id()]).apply)

    def test_all_evidence_required(self):
        base = ["--upload-id", new_id(), "--apply"]
        fields = [["--operator", "test"], ["--evidence", "offline-01"], ["--drained"],
                  ["--no-inflight"], ["--expected", "a" * 64]]
        for field in fields:
            with self.subTest(missing=field[0]), self.assertRaises(Blocked):
                arguments(base + [v for pair in fields if pair != field for v in pair])


PORT = os.getenv("FC1_GOVERNANCE_MYSQL", "")
ENDPOINT = os.getenv("FC1_TEST_MINIO", "")


@unittest.skipUnless(re.fullmatch("[0-9]{1,5}", PORT) and re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", ENDPOINT),
                     "需要本机隔离 MySQL 和 MinIO")
class OfflineTest(unittest.TestCase):
    def setUp(self):
        import boto3
        import pymysql

        schema = "fc1_recovery_" + uuid.uuid4().hex
        self.db = pymysql.connect(host="127.0.0.1", port=int(PORT), user="root",
                                  password=os.environ["FC1_TEST_PASSWORD"], autocommit=True,
                                  cursorclass=pymysql.cursors.DictCursor)
        self.addCleanup(self.db.close)
        self.cur = self.db.cursor()
        self.addCleanup(self.cur.close)
        self.cur.execute("CREATE DATABASE " + schema)
        self.addCleanup(self.cur.execute, "DROP DATABASE " + schema)
        self.db.select_db(schema)
        init = Path(__file__).resolve().parents[2] / "databases/init/file.sql"
        for statement in init.read_text().split(";"):
            if statement.strip():
                self.cur.execute(statement)
        self.bucket = "fc1-" + new_id()
        self.s3 = boto3.client("s3", endpoint_url=ENDPOINT, region_name="us-east-1",
                               aws_access_key_id="asset-fixture", aws_secret_access_key="asset-fixture-secret")
        self.s3.create_bucket(Bucket=self.bucket)
        self.addCleanup(self.s3.delete_bucket, Bucket=self.bucket)
        self.id, self.file = new_id(), new_id()
        self.key = {"Bucket": self.bucket, "Key": "original/" + self.file}
        self.cur.execute("INSERT INTO file_upload VALUES (%s,%s,'actor','file','{}','{}','CANCELLED',1,%s,0)",
                         (self.id, self.file, "a" * 64))
        self.cur.execute("INSERT INTO file_put VALUES (%s,%s,1,1)", (self.id, new_id()))
        self.cur.execute("INSERT INTO file_object VALUES (%s,'STAGED',1,'actor',NULL,%s,1)", (self.file, self.id))
        self.cur.execute("""
            INSERT INTO file_catalog(file_id,revision,resource_code,filename,media,byte_count,policy_id,updated_at,reserved_bytes)
            VALUES (%s,1,'image','test.png','image/png',10,'PUBLIC_RESOURCE',1,10)
            """, (self.file,))

        self.cur.execute("UPDATE file_storage SET reserved_bytes=10")
        self.cur.execute("INSERT INTO file_quota VALUES (UUID(),'default','',0,NULL,0,10,1)")

    def balances(self, expected):
        for table in ("file_catalog", "file_storage", "file_quota"):
            self.cur.execute(f"SELECT reserved_bytes FROM {table}")
            self.assertEqual(expected, self.cur.fetchone()["reserved_bytes"])

    def inspect(self, expected=None):
        argv = ["--upload-id", self.id]
        if expected:
            argv += ["--apply", "--expected", expected, "--operator", "test", "--evidence", "offline-01",
                     "--drained", "--no-inflight"]
        return resolve(self.db, self.s3, self.bucket, ENDPOINT, arguments(argv))

    def protected(self):
        self.balances(10)
        self.cur.execute("SELECT reservation, state FROM file_object JOIN file_put ON reservation=upload_id")
        self.assertEqual(self.cur.fetchone(), dict(reservation=self.id, state="STAGED"))
        self.cur.execute("SELECT revision, orphan_at FROM file_catalog")
        self.assertEqual(self.cur.fetchone(), dict(revision=1, orphan_at=None))
        self.cur.execute("SELECT * FROM file_audit")
        self.assertIsNone(self.cur.fetchone())

    def test_preview_and_single_release(self):
        result = self.inspect()
        self.assertFalse(result["applied"])
        self.protected()
        self.assertTrue(self.inspect(result["expected"])["applied"])
        self.balances(0)
        with self.assertRaises(Blocked):
            self.inspect(result["expected"])
        self.cur.execute("""
            SELECT u.state, o.state AS object_state, o.reservation, c.revision, a.action_code
            FROM file_upload u JOIN file_object o USING(file_id) JOIN file_catalog c USING(file_id)
            JOIN file_audit a USING(file_id)
            """)
        self.assertEqual(self.cur.fetchall(), [dict(state="CANCELLED", object_state="ORPHAN", reservation=None,
                                                   revision=2, action_code="RESOLVE_MISSING_ORIGINAL")])

    def test_expired_and_generation_change_after_storage_check(self):
        self.cur.execute("UPDATE file_upload SET state='EXPIRED'")
        digest = self.inspect()["expected"]
        from resolve_missing_original import check_storage

        def changed(*args):
            check_storage(*args)
            self.cur.execute("UPDATE file_put SET writer_id=%s", (new_id(),))

        with patch("resolve_missing_original.check_storage", changed), self.assertRaises(Blocked):
            self.inspect(digest)
        self.protected()
        self.assertTrue(self.inspect(self.inspect()["expected"])["applied"])

    def test_reject_nonterminal_reference_or_active_work(self):
        for query, reset in (
            ("UPDATE file_upload SET state='CREATED'", "UPDATE file_upload SET state='CANCELLED'"),
            ("INSERT INTO file_reference SELECT REPEAT('b',64),'key',1,UUID(),file_id,'file' FROM file_upload",
             "DELETE FROM file_reference"),
            ("UPDATE file_put_slot SET units=1, expires_at=9999999999999", "UPDATE file_put_slot SET units=0"),
            ("UPDATE file_catalog SET cleanup_id=UUID()", "UPDATE file_catalog SET cleanup_id=NULL"),
        ):
            self.cur.execute(query)
            with self.subTest(query=query), self.assertRaises(Blocked):
                self.inspect()
            self.protected()
            self.cur.execute(reset)

    def test_late_object_and_multipart_block_release(self):
        digest = self.inspect()["expected"]
        upload = self.s3.create_multipart_upload(**self.key)
        try:
            with self.assertRaises(Blocked):
                self.inspect(digest)
        finally:
            self.s3.abort_multipart_upload(**self.key, UploadId=upload["UploadId"])
        self.s3.put_object(**self.key, Body=b"wrong")
        self.addCleanup(self.s3.delete_object, **self.key)
        with self.assertRaises(Blocked):
            self.inspect(digest)
        self.protected()

    def test_audit_failure_rolls_back(self):
        import pymysql

        digest = self.inspect()["expected"]
        self.cur.execute("ALTER TABLE file_audit ADD CHECK(action_code<>'RESOLVE_MISSING_ORIGINAL')")
        with self.assertRaises(pymysql.MySQLError):
            self.inspect(digest)
        self.protected()


if __name__ == "__main__":
    unittest.main()
