"""用回环临时端口验证真实 MyBatis 与初装 MySQL，不使用已有数据库或私有材料。"""
import os
from pathlib import Path
import secrets
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]


def run():
    password = secrets.token_hex(32)
    container = subprocess.check_output([
        "docker", "run", "--rm", "-d", "--pull=never", "-p", "127.0.0.1::3306",
        "-e", "MYSQL_ROOT_HOST=localhost", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes",
        "mysql:8.4", "--innodb-buffer-pool-size=64M", "--performance-schema=OFF"
    ], text=True, timeout=30).strip()
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", container, "sh", "-c",
                               'test "$(cat /proc/1/comm)" = mysqld && mysqladmin -uroot ping --silent'],
                              capture_output=True, timeout=5).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("MySQL 未就绪")
        port = subprocess.check_output(["docker", "port", container, "3306/tcp"], text=True).strip().split(":")[-1]
        sql = [f"CREATE USER 'isolated'@'%' IDENTIFIED BY '{password}';", "SET @ingot_platform_hash='test-only';"]
        tasks = []
        for service, test in (("iam", "FieldCryptoPersistenceTest"), ("member", "MemberFieldCryptoTest")):
            sql.extend([f"CREATE DATABASE field_{service}; USE field_{service};",
                        (ROOT / f"databases/init/{service}.sql").read_text(),
                        f"GRANT SELECT, INSERT, UPDATE, DELETE ON field_{service}.* TO 'isolated'@'%';"])
            tasks.extend([f":ingot-service:ingot-{service}:ingot-{service}-provider:test", "--rerun", "--tests", "*" + test])
        subprocess.run(["docker", "exec", "-i", container, "mysql", "-uroot", "--default-character-set=utf8mb4"],
                       input="\n".join(sql), text=True, check=True, timeout=90)
        subprocess.run(["./gradlew", "--offline", "--continue", *tasks], cwd=ROOT, check=True,
                       env=dict(os.environ, INGOT_FIELD_TEST_PASSWORD=password, INGOT_FIELD_TEST_PORT=port))
    finally:
        subprocess.run(["docker", "stop", "--timeout", "5", container], check=True, timeout=20)


if __name__ == "__main__":
    run()
