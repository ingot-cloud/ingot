-- 从已有且由密文认证的索引字段推导通道，旧写入者无需填写该列。
ALTER TABLE auth_security_outbox
  ADD COLUMN outbox_channel varchar(10) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
    (CASE WHEN id LIKE 'projection:%' THEN 'PROJECTION'
          WHEN root_id IS NOT NULL OR operation_id IS NOT NULL THEN 'SECURITY'
          ELSE 'AUDIT' END) VIRTUAL,
  ALGORITHM=INPLACE, LOCK=NONE;
