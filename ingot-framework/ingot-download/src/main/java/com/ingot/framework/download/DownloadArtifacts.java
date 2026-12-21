package com.ingot.framework.download;

import java.time.Instant;
import java.util.Collection;
import java.util.Set;

/**
 * <p>来源完成产物登记，任务提交与引用事件使用同一事务。</p>
 * @author jy
 * @since 1.0.0
 */
public interface DownloadArtifacts {
    void publish(DownloadTaskRecord task,DownloadFile file,Instant now);
    void expire(DownloadTaskRecord task,Instant now);
    Set<String> confirmed(Collection<String> references);
}
