"""FC1 合成成员及缩略图内容核验。预期摘要来自独立验证的夹具。"""
import hashlib
import json
import re


def member_refs(items, expected):
    refs = []
    for item in items:
        row = item["record"]
        ref = row["avatar"]
        fixture = expected[str(row["id"])]
        if (fixture["refId"], fixture["version"], fixture["name"]) != (
            ref["refId"], ref["version"], row["displayName"]
        ):
            raise ValueError("成员与预期引用不匹配")
        refs.append(ref["refId"])
    return refs


def verify_batch(content_type, data, requested, by_ref):
    """按 manifest 的 part 名关联图片，允许物理分片乱序，拒绝重复及额外分片。"""
    match = re.fullmatch(r'multipart/form-data;\s*boundary="?([A-Za-z0-9-]{1,70})"?', content_type)
    if not match:
        raise ValueError("缺少 multipart 边界")
    boundary = b"--" + match[1].encode()
    if not data.startswith(boundary + b"\r\n") or not data.endswith(boundary + b"--\r\n"):
        raise ValueError("响应不完整")
    parts = {}
    for part in data[len(boundary) + 2 : -len(boundary) - 6].split(b"\r\n" + boundary + b"\r\n"):
        header, payload = part.split(b"\r\n\r\n", 1)
        name = re.search(rb'\bname="([^"]+)"', header)[1].decode()
        if name in parts or (name != "manifest" and b"content-type: image/png" not in header.lower()):
            raise ValueError("重复分片或分片格式错误")
        parts[name] = payload
    manifest = json.loads(parts.pop("manifest"))
    if manifest["size"] != "SMALL" or [e["refId"] for e in manifest["items"]] != requested:
        raise ValueError("清单与请求引用不匹配")
    for item in manifest["items"]:
        fixture = by_ref[item["refId"]]
        payload = parts.pop(item["part"])
        if (
            item["status"] != "OK"
            or item["version"] != fixture["version"]
            or item["contentType"] != "image/png"
            or len(payload) != item["bytes"]
            or hashlib.sha256(payload).hexdigest() != fixture["sha256"]
        ):
            raise ValueError("头像分片与对应成员的预期摘要不符")
    if parts:
        raise ValueError("存在额外分片")
