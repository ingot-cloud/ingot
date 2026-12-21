package com.ingot.cloud.file;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.ingot.cloud.file.api.FileProtocol.Event;
import com.ingot.cloud.file.api.FileProtocol.Receipt;
import com.ingot.framework.file.FileClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * <p>仅接受以注册来源的事件密钥签名的请求。系统通道不接受用户委托。</p>
 * @author jy
 * @since 1.0.0
 */
@Component
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class FileEvents {
    /** 一条受信服务到 File 的独立通道。 */
    record Peer(String source, FileClient verifier) {}
    private final FileData data;
    private final ReferenceInbox inbox;
    private final Map<String,Peer> peers;

    FileEvents(FileData data,ReferenceInbox inbox,List<Peer> registry) {
        this.data=data;
        this.inbox=inbox;
        this.peers=registry.stream().collect(Collectors.toUnmodifiableMap(Peer::source,Function.identity()));
    }

    Receipt receive(FileClient.Proof proof,byte[] body) throws java.io.IOException {
        Peer peer=peers.get(proof.caller());
        FileFailure.access(peer!=null && peer.verifier().verify(proof,FileClient.EVENTS,body,"",this::claim));
        Event event=data.json.readerFor(Event.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(body);
        FileFailure.input(event!=null && event.key()!=null && event.eventId()!=null);
        return inbox.apply(peer.source(),event);
    }

    private boolean claim(String key,long expires) {
        try { return data.db.update("INSERT INTO file_replay VALUES(?,?)",key,expires)==1; }
        catch (DuplicateKeyException duplicate) { return false; }
    }
}
