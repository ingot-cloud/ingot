package com.ingot.framework.download;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import com.ingot.framework.commons.model.download.DownloadTask;
import com.ingot.framework.commons.model.download.DownloadTaskStatus;
import com.ingot.framework.download.config.DownloadProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <p>下载任务门面：按来源裁决产物登记与访问，文件字节由文件服务处理。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Slf4j
public class DownloadCenter {

    private final DownloadTaskStore store;
    private final DownloadArtifacts artifacts;
    private final DownloadProperties properties;
    private final Executor executor;
    private final Map<String, DownloadSourceAccess> accesses;
    private final Clock clock;

    /**
     * 绑定存储、对象存储与执行器。
     * <p>执行器需在提交时绑定当前认证，来源复核需建索引，Lombok 无法表达，保留显式构造器。</p>
     *
     * @param store 任务存储
     * @param oss 对象存储
     * @param properties 配置
     * @param executor 生成文件的执行器
     * @param accesses 各来源的权限复核
     * @param clock 时钟
     */
    public DownloadCenter(DownloadTaskStore store, DownloadArtifacts artifacts, DownloadProperties properties, Executor executor,
            List<DownloadSourceAccess> accesses, Clock clock) {
        this.store = store;
        this.artifacts = artifacts;
        this.properties = properties;
        this.executor = new DelegatingSecurityContextExecutor(executor);
        Map<String, DownloadSourceAccess> index = new LinkedHashMap<>();
        for (DownloadSourceAccess access : accesses == null ? List.<DownloadSourceAccess>of() : accesses) {
            if (index.putIfAbsent(access.source(), access) != null) {
                throw new IllegalStateException("下载来源重复注册: " + access.source());
            }
        }
        this.accesses = Map.copyOf(index);
        this.clock = clock;
    }

    /**
     * 登记任务并在当前事务提交后开始生成；无事务时立即开始。
     *
     * @param request 归属与展示信息
     * @param job 生成文件
     * @return 任务 ID
     * @throws IllegalStateException 来源未注册权限复核
     */
    public long submit(DownloadRequest request, DownloadJob job) {
        if (artifacts==null) throw new DownloadCenterException(DownloadCenterError.LINK_UNAVAILABLE);
        if (!accesses.containsKey(request.source())) {
            throw new IllegalStateException("下载来源未注册权限复核: " + request.source());
        }
        Instant now = clock.instant();
        long id = store.nextId();
        store.insert(new DownloadTaskRecord(id, request.owner(), request.source(), request.title(),
                DownloadTaskStatus.PENDING, null, null, null, null, null, now, null, null,
                now.plus(properties.getRetention())));
        Runnable dispatch = () -> dispatch(id, request.owner(), job);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatch.run();
                }
            });
        } else {
            dispatch.run();
        }
        return id;
    }

    /**
     * 按创建时间倒序分页列出归属下的任务。
     *
     * @param owner 归属
     * @param page 从 1 开始的页码
     * @param size 每页条数
     * @return 当前页
     */
    public DownloadTaskPage page(DownloadOwner owner, int page, int size) {
        long total = store.count(owner);
        if (total == 0) {
            return new DownloadTaskPage(List.of(), 0);
        }
        Instant now = clock.instant();
        var tasks = store.page(owner, (long)(page-1)*size,size);
        return new DownloadTaskPage(views(tasks,now),total);
    }

    public DownloadTask get(DownloadOwner owner,long id) {
        return views(List.of(require(owner,id)),clock.instant()).getFirst();
    }

    private boolean permitted(DownloadTaskRecord row) {
        var source=accesses.get(row.source());
        if (source==null) return false;
        try { source.check(row.owner()); return true; }
        catch (com.ingot.framework.commons.error.BizException failure) {
            if (com.ingot.framework.commons.model.iam.IamReasonCode.ACTION_DENIED.getCode().equals(failure.getCode())) return false;
            throw failure;
        }
    }

    private List<DownloadTask> views(List<DownloadTaskRecord> tasks,Instant now) {
        Map<String,Boolean> decisions=new LinkedHashMap<>();
        var refs=tasks.stream().filter(row->!expired(row,now) && row.status()==DownloadTaskStatus.SUCCEEDED)
                .filter(row->decisions.computeIfAbsent(row.source(),k->permitted(row)))
                .map(DownloadTaskRecord::refId).filter(java.util.Objects::nonNull).toList();
        var confirmed=refs.isEmpty() || artifacts==null?java.util.Set.<String>of():artifacts.confirmed(refs);
        return tasks.stream().map(row->{
            boolean expired=expired(row,now)||row.status()==DownloadTaskStatus.EXPIRED;
            var status=expired && row.status()==DownloadTaskStatus.SUCCEEDED ? DownloadTaskStatus.EXPIRED:row.status();
            boolean finished=status==DownloadTaskStatus.SUCCEEDED || status==DownloadTaskStatus.EXPIRED;
            var availability=DownloadTask.Availability.UNAVAILABLE;
            com.ingot.framework.commons.model.common.FileRef ref=null;
            if (expired) availability=DownloadTask.Availability.EXPIRED;
            else if (status!=DownloadTaskStatus.FAILED && decisions.computeIfAbsent(row.source(),k->permitted(row))) {
                availability=DownloadTask.Availability.PREPARING;
                if (status==DownloadTaskStatus.SUCCEEDED && row.refId()!=null && confirmed.contains(row.refId())) {
                    ref=com.ingot.framework.commons.model.common.FileRef.of(row.refId());
                    if (ref!=null) availability=DownloadTask.Availability.AVAILABLE;
                }
            }
            return new DownloadTask(String.valueOf(row.id()),row.source(),row.title(),status,
                    finished?row.filename():null,finished?row.fileSize():null,
                    status==DownloadTaskStatus.FAILED?row.failureReason():null,row.createdAt(),row.completedAt(),
                    row.expiresAt(),availability,ref);
        }).toList();
    }

    public void cleanup() {
        if (artifacts==null) return;
        Instant now=clock.instant();
        for (var row:store.listExpired(now,properties.getCleanupBatchSize())) {
            try { artifacts.expire(row,now); }
            catch (RuntimeException unavailable) { log.warn("[Download] 到期任务等待重试 task={}",row.id()); }
        }
        store.failStale(now.minus(properties.getRunTimeout()),DownloadFailures.STALE,now);
        store.purge(now.minus(properties.getRecordRetention()));
    }

    private void dispatch(long id, DownloadOwner owner, DownloadJob job) {
        try {
            executor.execute(() -> run(id, owner, job));
        } catch (RejectedExecutionException exception) {
            log.warn("[Download] 执行队列已满 task={}", id);
            store.markFailed(id, DownloadFailures.BUSY, clock.instant());
        }
    }

    private void run(long id, DownloadOwner owner, DownloadJob job) {
        if (!store.markRunning(id, clock.instant())) {
            return;
        }
        DownloadFile file;
        try {
            file = job.produce();
        } catch (DownloadJobException exception) {
            store.markFailed(id, exception.getMessage(), clock.instant());
            return;
        } catch (RuntimeException exception) {
            log.warn("[Download] 生成文件失败 task={}", id, exception);
            store.markFailed(id, DownloadFailures.GENERATE, clock.instant());
            return;
        }
        if (file == null || file.content() == null || isBlank(file.filename())) {
            store.markFailed(id, DownloadFailures.GENERATE, clock.instant());
            return;
        }
        try {
            artifacts.publish(require(owner,id),file,clock.instant());
        } catch (RuntimeException failure) {
            // 只允许仍在运行的原任务转失败。提交结果未知时绝不删除对象。
            log.warn("[Download] 登记结果待来源核对 task={}",id);
            store.markFailed(id,DownloadFailures.STORE,clock.instant());
        }
    }

    private DownloadTaskRecord require(DownloadOwner owner, long id) {
        DownloadTaskRecord row = store.find(owner, id);
        if (row == null) {
            throw new DownloadCenterException(DownloadCenterError.NOT_FOUND);
        }
        return row;
    }

    private static boolean expired(DownloadTaskRecord row, Instant now) {
        return row.expiresAt() != null && !row.expiresAt().isAfter(now);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
