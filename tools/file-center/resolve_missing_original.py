"""仅限停写窗口。逐单复核终态上传的缺失原件，默认只读。见 MISSING-ORIGINAL.md。"""
import argparse
import hashlib
import json
import os
import re
import sys
import time
import uuid
from urllib.parse import urlsplit


class Blocked(Exception):
    """无法证明可释放，保持原有预留。"""


def require(ok, message):
    if not ok:
        raise Blocked(message)


def arguments(argv):
    p = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    p.add_argument("--upload-id", required=True, type=uuid.UUID)
    p.add_argument("--apply", action="store_true")
    p.add_argument("--expected", help="本次停写窗口内只读核验返回的快照摘要")
    p.add_argument("--operator", help="已授权的操作人编号")
    p.add_argument("--evidence", help="停写、原桶及存储排空证据单号")
    p.add_argument("--drained", action="store_true", help="已封闭所有入口，全部写入者已停机排空")
    p.add_argument("--no-inflight", action="store_true", help="存储侧已确认原桶无在途、延迟及重试写入")
    a = p.parse_args(argv)
    if a.apply:
        require(a.drained and a.no_inflight, "须确认应用及存储两侧均已排空")
        require(re.fullmatch("[0-9a-f]{64}", a.expected or ""), "需要核验摘要")
        for value in (a.operator, a.evidence):
            require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}", value or ""), "需要操作人和证据编号")
    return a


def check_storage(s3, bucket, file_id):
    """普通 404、删除标记、历史版本、未完成分片均不构成原件永久缺失的证据。"""
    from botocore.exceptions import ClientError

    key = "original/" + file_id
    s3.head_bucket(Bucket=bucket)
    parts = s3.list_multipart_uploads(Bucket=bucket, Prefix=key, MaxUploads=1)
    require(parts.get("IsTruncated") is False and not parts.get("Uploads"), "存在未完成分片或结果不完整")
    versions = s3.list_object_versions(Bucket=bucket, Prefix=key, MaxKeys=1)
    require(versions.get("IsTruncated") is False and not versions.get("Versions")
            and not versions.get("DeleteMarkers"), "存在版本、删除标记或结果不完整")
    try:
        response = s3.get_object(Bucket=bucket, Key=key, Range="bytes=0-0")
    except ClientError as error:
        r = error.response
        require(r["ResponseMetadata"]["HTTPStatusCode"] == 404 and r["Error"]["Code"] == "NoSuchKey"
                and "x-amz-delete-marker" not in r["ResponseMetadata"]["HTTPHeaders"],
                "对象存储未明确报告原件缺失")
    else:
        response["Body"].close()
        raise Blocked("原件已到达，交由在线完整性核对")


def inspect_row(cur, upload, target, lock=False):
    # 锁顺序与 OriginalWrites 一致。先核对上传单，再核对原写入代次与对象预留。
    suffix = " FOR UPDATE" if lock else ""
    cur.execute("SELECT file_id, state, received, digest, source_id, expires_at FROM file_upload "
                "WHERE upload_id=%s" + suffix, (upload,))
    row = cur.fetchone()
    now = int(time.time() * 1000)
    require(row and row["state"] in ("CANCELLED", "EXPIRED") and row["received"] == 0
            and (row["state"] != "EXPIRED" or row["expires_at"] <= now)
            and re.fullmatch("[0-9a-f]{64}", row["digest"] or ""), "上传未终结或已收件")
    file = row["file_id"]
    require(str(uuid.UUID(file)) == file, "文件号异常")
    cur.execute("SELECT writer_id, attempts, next_check FROM file_put WHERE upload_id=%s" + suffix, (upload,))
    writer = cur.fetchone()
    require(writer and str(uuid.UUID(writer["writer_id"])) == writer["writer_id"], "无未决写入，请核对审计")
    cur.execute("""
        SELECT o.content_version, c.revision, c.updated_at, c.storage_id, c.tenant_id, c.reserved_bytes
        FROM file_object o
        JOIN file_catalog c USING(file_id)
        WHERE o.file_id=%s AND o.state='STAGED' AND o.reservation=%s AND c.cleanup_id IS NULL
        AND c.storage_id='default' AND c.used_bytes=0 AND c.reserved_bytes=c.byte_count AND c.reserved_bytes>0
        AND c.orphan_at IS NULL AND c.trashed_at IS NULL AND c.public_id IS NULL AND c.published=0
        """ + suffix, (file, upload))
    obj = cur.fetchone()
    require(obj, "对象不在原始预留状态")
    cur.execute("""
        SELECT 1 WHERE EXISTS (SELECT 1 FROM file_put_slot WHERE units>0 AND expires_at>%s)
           OR EXISTS (SELECT 1 FROM file_operation WHERE state='PENDING' OR active_key IS NOT NULL)
           OR EXISTS (SELECT 1 FROM file_inbox WHERE applied=0 OR conflict=1)
           OR EXISTS (SELECT 1 FROM file_reference_conflict)
           OR EXISTS (SELECT 1 FROM file_expiry_check WHERE upload_id=%s)
        """, (now, upload))
    require(not cur.fetchone(), "仍有活动传输、未决操作、引用冲突或过期核对任务")
    for table in ("file_reference", "file_link_history", "file_variant", "file_variant_put",
                  "file_image_job", "file_cleanup"):
        cur.execute(f"SELECT 1 FROM {table} WHERE file_id=%s LIMIT 1" + suffix, (file,))
        require(not cur.fetchone(), "存在引用、派生或清理记录")
    cur.execute("SELECT @@server_uuid AS server_id, DATABASE() AS db, @@read_only AS replica")
    server = cur.fetchone()
    require(not server["replica"], "必须连接可写主库")
    snapshot = json.dumps([target, server, upload, row, writer, obj], sort_keys=True)
    return file, row["state"], writer["writer_id"], hashlib.sha256(snapshot.encode()).hexdigest()


def resolve(db, s3, bucket, endpoint, args):
    upload = str(args.upload_id)
    target = (endpoint, bucket, s3.meta.region_name)
    with db.cursor() as cur:
        cur.execute("START TRANSACTION READ ONLY")
        try:
            file, state, writer, fingerprint = inspect_row(cur, upload, target)
        finally:
            db.rollback()
        if args.apply:
            require(args.expected == fingerprint, "与只读快照不符")
        check_storage(s3, bucket, file)
        report = dict(uploadId=upload, fileId=file, state=state, expected=fingerprint, applied=False)
        if not args.apply:
            return report

        # 停写和存储排空是外部前提。对象服务调用不占用数据库行锁。
        db.begin()
        try:
            current = inspect_row(cur, upload, target, lock=True)
            require(current == (file, state, writer, fingerprint), "加锁时状态或写入代次已变化")
            now = int(time.time() * 1000)
            request = str(uuid.uuid4())
            cur.execute("DELETE FROM file_put WHERE upload_id=%s AND writer_id=%s", (upload, writer))
            require(cur.rowcount == 1, "写入代次异常")
            cur.execute("UPDATE file_object SET reservation=NULL, state='ORPHAN' "
                        "WHERE file_id=%s AND state='STAGED' AND reservation=%s", (file, upload))
            require(cur.rowcount == 1, "预留已变化")
            cur.execute("""
                UPDATE file_storage s JOIN file_catalog c ON c.storage_id=s.storage_id
                  SET s.reserved_bytes=s.reserved_bytes-c.reserved_bytes
                WHERE c.file_id=%s AND s.reserved_bytes>=c.reserved_bytes
                """, (file,))
            require(cur.rowcount == 1, "空间预留异常")
            cur.execute("""
                UPDATE file_quota q JOIN file_catalog c ON c.storage_id=q.storage_id AND COALESCE(c.tenant_id,'')=q.tenant_key
                  SET q.reserved_bytes=q.reserved_bytes-c.reserved_bytes
                WHERE c.file_id=%s AND q.reserved_bytes>=c.reserved_bytes
                """, (file,))
            require(cur.rowcount == 1, "归属预留异常")
            cur.execute("UPDATE file_catalog SET revision=revision+1, reserved_bytes=0, orphan_at=%s, updated_at=%s "
                        "WHERE file_id=%s AND cleanup_id IS NULL", (now, now, file))
            require(cur.rowcount == 1, "目录已变化")
            cur.execute("""
                INSERT INTO file_audit
                (audit_id, occurred_at, request_id, actor_id, file_id, action_code, outcome, reason_text)
                VALUES (%s,%s,%s,%s,%s,'RESOLVE_MISSING_ORIGINAL','COMMITTED',%s)
                """, (str(uuid.uuid4()), now, request, args.operator, file,
                      f"upload={upload} evidence={args.evidence} snapshot={fingerprint}"))
            db.commit()
        except BaseException:
            db.rollback()
            raise
        return dict(report, applied=True, requestId=request)


def run(args):
    import boto3
    import pymysql
    from botocore.config import Config

    # 使用目标 File 的有效环境。禁止 SDK 从其他身份、默认端点或代理发现凭据。
    env = os.environ
    host = env["MYSQL_HOST"]
    endpoint = env["MINIO_URL"]
    url = urlsplit(endpoint)
    local = ("127.0.0.1", "::1", "localhost")
    require(url.hostname and not url.username and not url.password and not url.query and not url.fragment
            and url.path in ("", "/") and (url.scheme == "https" or url.scheme == "http" and url.hostname in local),
            "存储端点必须为本机或 HTTPS 原点")
    bucket = env["FC1_BUCKET"]
    require(re.fullmatch("[a-z0-9-]{3,63}", bucket), "桶名错误")
    require(env["MINIO_ACCESS_KEY"] and env["MINIO_SECRET_KEY"], "缺少存储凭据")
    s3 = boto3.client("s3", endpoint_url=endpoint, region_name=env["FC1_REGION"],
                      aws_access_key_id=env["MINIO_ACCESS_KEY"], aws_secret_access_key=env["MINIO_SECRET_KEY"],
                      config=Config(s3={"addressing_style": "path"}, proxies={}, connect_timeout=4, read_timeout=8,
                                    retries={"total_max_attempts": 1}))
    tls = {} if host in local else dict(ssl_ca=env["MYSQL_SSL_CA"], ssl_verify_cert=True, ssl_verify_identity=True)
    with pymysql.connect(host=host, port=int(env["MYSQL_PORT"]), user=env["MYSQL_USERNAME"],
                         password=env["MYSQL_PASSWORD"], database=env["MYSQL_DATABASE"], autocommit=False,
                         cursorclass=pymysql.cursors.DictCursor, connect_timeout=4, read_timeout=10,
                         write_timeout=10, **tls) as db:
        return resolve(db, s3, bucket, endpoint, args)


if __name__ == "__main__":
    try:
        print(json.dumps(run(arguments(sys.argv[1:]))))
    except Blocked as exc:
        sys.exit("拒绝处置：" + str(exc))
    except Exception as exc:
        sys.exit("核验或提交异常（" + type(exc).__name__ + "），保持停写并核对主库状态及审计，禁止直接重试")
