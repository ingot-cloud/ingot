package com.ingot.cloud.file;

import java.net.URI;
import java.time.Clock;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.framework.file.*;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.web.context.request.*;

/**
 * <p>只从站点配置登记受信来源。缩略图权限由来源在同一次委托中复核。</p>
 * @author jy
 * @since 1.0.0
 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled"},havingValue="true")
class BusinessSources implements AutoCloseable {
    private final Map<String,RemoteFileSource> sources=new HashMap<>();
    private final Map<String,FileEvents.Peer> peers=new HashMap<>();

    BusinessSources(Environment env,Clock clock,FileConfiguration.Identity identity,ObjectMapper json,
            org.springframework.beans.factory.ObjectProvider<com.ingot.framework.security.file.FileIsolation.Transport> transport) {
        var channel=transport.getIfAvailable();
        Set<String> secrets=new HashSet<>();
        for (String name:List.of("iam","member")) {
            String prefix="ingot.file.business."+name+".";
            URI origin=URI.create(env.getRequiredProperty(prefix+"origin"));
            if (name.equals("iam")) {
                secret(env,prefix+"artifact-key",secrets);
                secret(env,prefix+"resolve-key",secrets);
            }
            var signing=new FileClient("file",name,secret(env,prefix+"request-key",secrets),clock);
            var verifier=new FileClient(name,"file",secret(env,prefix+"event-key",secrets),clock);
            peers.put(name,new FileEvents.Peer(name,verifier));
            sources.put(name,new RemoteFileSource(name,origin,signing,()->{
                var req=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
                return new RemoteFileSource.Identity(identity.current(),req.getHeader("Authorization"));
            },json,channel==null?null:channel.ssl()));
        }
    }

    private static byte[] secret(Environment env,String key,Set<String> used) {
        byte[] decoded=Base64.getDecoder().decode(env.getRequiredProperty(key));
        if (!used.add(Base64.getEncoder().encodeToString(decoded))) throw new IllegalArgumentException("文件服务密钥重复");
        return decoded;
    }

    @Bean FileEvents.Peer iamEvents() { return peers.get("iam"); }
    @Bean FileEvents.Peer memberEvents() { return peers.get("member"); }

    RemoteFileSource source(String name) { return Objects.requireNonNull(sources.get(name)); }

    void register(FileSources registry) {
        var iam=sources.get("iam");
        registry.register(new FileSources.Route(Artifact.PURPOSE,"TENANT",true,Artifact.RESOURCE,"artifact",iam,
                actor->{ throw new FileFailure(403,"ActionDenied"); },null));
        registry.register(new FileSources.Read("TENANT",Artifact.RESOURCE,"artifact","DOWNLOAD",iam,actor->{
            FileFailure.access(actor.equals(FileActor.current()));
            return FileActor.until();
        }));
        Set<List<String>> seen=new HashSet<>();
        for (var purpose:ImageUploadPurpose.values()) {
            var use=ImageUse.of(purpose);
            var source=sources.get(use.source());
            FileSources.Gate gate=actor->{
                FileFailure.access(actor.equals(FileActor.current()));
                return FileActor.until();
            };
            registry.register(new FileSources.Route(use.code(),use.domain(),use.targeted(),use.resource(),use.field(),
                    source,gate,use.rule().conversion()));
            var domains=ImageUse.APPLICATION.equals(use.resource())?List.of("TENANT","PLATFORM"):List.of(use.domain());
            for (String domain:domains) {
                if (seen.add(List.of(domain,use.resource(),use.field())))
                    registry.register(new FileSources.Read(domain,use.resource(),use.field(),"THUMBNAIL",source,gate));
            }
        }
    }

    @Override public void close() { sources.values().forEach(RemoteFileSource::close); }
}
