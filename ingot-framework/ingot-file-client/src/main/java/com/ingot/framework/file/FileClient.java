package com.ingot.framework.file;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.BiPredicate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * <p>每对调用者、目标服务和用途持有独立凭据。对实际发送的字节签名，重试保留业务号并重新签名。</p>
 * @author jy
 * @since 1.0.0
 */
public final class FileClient {
    public static final String REFERENCES = "/inner/file/v1/references/check";

    /** 按固定用途派生隔离的清理核对身份。签名仅用于引用裁决与过期凭证封存。 */
    public FileClient cleanup() {
        return new FileClient("file-cleanup",receiver,HexFormat.of().parseHex(hmac("FC1","references",sender,receiver)),clock);
    }

    /** IAM 导入私件不允许作为导出文件注册。 */
    public static final String WORKBOOKS = "/inner/file/v1/workbooks/";
    public static final int WORKBOOK_LIMIT = 32 * 1024 * 1024;

    /** 从产物通道隔离出仅用于导入私件的签名身份。 */
    public FileClient workbooks() {
        return new FileClient("iam-workbooks", receiver,
                HexFormat.of().parseHex(hmac("FC1", "private-workbooks", sender, receiver)), clock);
    }

    public static final String ARTIFACTS = "/inner/file/v1/artifacts";
    public static final String EVENTS = "/inner/file/v1/reference-events";
    private final String sender;
    private final String receiver;
    private final SecretKeySpec key;
    private final Clock clock;

    /** 仅接受服务注册表内的名称和独立强密钥。 */
    public FileClient(String sender, String receiver, byte[] secret, Clock clock) {
        if (!sender.matches("[a-z0-9-]{1,100}") || !receiver.matches("[a-z0-9-]{1,100}") ||
                sender.equals(receiver) || secret.length < 32) throw new IllegalArgumentException("服务凭据配置错误");
        this.sender = sender;
        this.receiver = receiver;
        this.key = new SecretKeySpec(secret, "HmacSHA256");
        this.clock = clock;
    }

    /** 用于单向通道的请求头，验签后才可解析事件。 */
    public record Proof(String caller, long timestamp, String nonce, String signature) {
        @Override public String toString() { return "FileProof[redacted]"; }
    }

    /** identity 为委托身份的规范化内容，系统事件固定使用空串。 */
    public Proof sign(String path, byte[] body, String identity) {
        long time = clock.millis();
        String nonce = UUID.randomUUID().toString();
        return new Proof(sender,time,nonce,mac(path,body,identity,time,nonce));
    }

    /** 接收端使用本机已重验的身份，claim 必须是跨节点原子插入。 */
    public boolean verify(Proof proof, String path, byte[] body, String identity, BiPredicate<String,Long> claim) {
        long now = clock.millis();
        if (proof == null || !sender.equals(proof.caller()) || proof.timestamp() < now-30000 ||
                proof.timestamp() > now+30000 || proof.nonce()==null || !proof.nonce().matches("[0-9a-f-]{36}") ||
                proof.signature()==null || !proof.signature().matches("[0-9a-f]{64}")) return false;
        String expected = mac(path,body,identity,proof.timestamp(),proof.nonce());
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                proof.signature().getBytes(StandardCharsets.US_ASCII)) &&
                claim.test(FileBindings.hash(sender+"/"+receiver+"/"+proof.nonce()),proof.timestamp()+30001);
    }

    /** 仅用于已规范化的业务写入意图，不能用无密钥摘要记录低熵字段。 */
    public String intent(String method, String path, String actor, byte[] canonical) {
        return hmac("intent",method,path,actor,digest(canonical));
    }

    /** 内网流式 PUT 在发送前按实际内容摘要签名，接收方流式复算。 */
    public Proof signPut(String path,String sha256) {
        long time=clock.millis();
        String nonce=UUID.randomUUID().toString();
        return new Proof(sender,time,nonce,hmac("FC1",sender,receiver,"PUT",path,sha256,Long.toString(time),nonce,FileBindings.hash("")));
    }

    public boolean verifyPut(Proof proof,String path,String sha256,BiPredicate<String,Long> claim) {
        long now=clock.millis();
        if (proof==null || !sender.equals(proof.caller()) || proof.timestamp()<now-30000 || proof.timestamp()>now+30000
                || !ImageCommand.validId(proof.nonce()) || proof.signature()==null || sha256==null
                || !sha256.matches("[0-9a-f]{64}")) return false;
        String expected=hmac("FC1",sender,receiver,"PUT",path,sha256,Long.toString(proof.timestamp()),proof.nonce(),FileBindings.hash(""));
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),proof.signature().getBytes(StandardCharsets.US_ASCII))
                && claim.test(FileBindings.hash(sender+"/"+receiver+"/"+proof.nonce()),proof.timestamp()+30001);
    }

    private String mac(String path,byte[] body,String identity,long time,String nonce) {
        return hmac("FC1",sender,receiver,"POST",path,digest(body),Long.toString(time),nonce,FileBindings.hash(identity));
    }

    private String hmac(String... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            for (String part:parts) {
                byte[] bytes=part.getBytes(StandardCharsets.UTF_8);
                mac.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                mac.update(bytes);
            }
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static String digest(byte[] body) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
