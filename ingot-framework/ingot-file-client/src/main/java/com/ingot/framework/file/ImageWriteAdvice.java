package com.ingot.framework.file;

import java.io.*;
import java.lang.reflect.Type;
import java.util.*;
import com.ingot.cloud.file.api.FileProtocol.Actor;
import com.ingot.framework.commons.model.iam.ImageUploadPurpose;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.*;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * <p>按已登记的业务写入口锁定一次操作。原始业务正文和首次密码均不落操作表。</p>
 * @author jy
 * @since 1.0.0
 */
@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ImageWriteAdvice extends RequestBodyAdviceAdapter {
    private static final String KEY=ImageWriteAdvice.class.getName();
    private final ObjectProvider<SourceFiles> source;
    public ImageWriteAdvice(ObjectProvider<SourceFiles> source) { this.source=source; }

    private static HttpServletRequest request() {
        return ((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
    }

    @Override public boolean supports(MethodParameter p,Type t,Class<? extends HttpMessageConverter<?>> c) {
        var req=request();
        return ImageCommand.route(req.getMethod(),req.getRequestURI().substring(req.getContextPath().length()))!=null;
    }

    @Override public HttpInputMessage beforeBodyRead(HttpInputMessage input,MethodParameter p,Type t,
            Class<? extends HttpMessageConverter<?>> c) throws IOException {
        var req=request();
        SourceFiles files=source.getIfAvailable();
        if (files==null) throw new Problem(503,"FileUnavailable");
        String path=req.getRequestURI().substring(req.getContextPath().length());
        var use=ImageCommand.route(req.getMethod(),path);
        String id=req.getHeader("Idempotency-Key");
        if (!ImageCommand.validId(id) || Collections.list(req.getHeaders("Idempotency-Key")).size()!=1)
            throw new Problem(400,"InvalidArgument");
        byte[] bytes=input.getBody().readAllBytes();
        ImageCommand cmd;
        try { cmd=ImageCommand.parse(use,path,bytes); }
        catch (IOException | IllegalArgumentException ex) { throw new Problem(400,"InvalidArgument"); }
        Actor actor=FileActor.current();
        if (!files.access.source().equals(use.source()) || !use.domain().equals(actor.domain()))
            throw new Problem(403,"ActionDenied");
        var digest=files.intent.intent(req.getMethod(),path,actor.key(),cmd.canonical());
        try {
            if (!files.bindings.begin(id,actor.key(),digest,use.code(),cmd.target(),cmd.uploadId()))
                throw new Problem(409,"FileStateConflict");
        } catch (FileBindings.IntentConflict conflict) { throw new Problem(409,"IdempotencyConflict"); }
        req.setAttribute(KEY,new Write(files,actor,id,use,cmd.target(),cmd.supplied(),cmd.uploadId(),cmd.icon()));
        return new HttpInputMessage() {
            public InputStream getBody() { return new ByteArrayInputStream(cmd.dto()); }
            public HttpHeaders getHeaders() { return input.getHeaders(); }
        };
    }

    private record Write(SourceFiles files,Actor actor,String id,ImageUse use,String target,
                         boolean supplied,String upload,String icon) {}

    /** 只允许在来源业务事务和真实目标已确定之后调用。 */
    public static String bind(ImageUploadPurpose purpose,String actualId,String existing) {
        Write w=(Write)request().getAttribute(KEY);
        if (w==null || purpose!=w.use.purpose() || !w.actor.equals(FileActor.current())
                || actualId==null || !actualId.matches("[1-9][0-9]{0,19}")
                || w.target!=null && !actualId.equals(w.target)
                || !actualId.equals(w.use.target(w.actor,actualId))) throw new Problem(403,"ActionDenied");
        var bindings=w.files.bindings;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status==STATUS_ROLLED_BACK) bindings.fail(w.id,w.actor.key(),1,true);
            }
        });
        if (!w.supplied) {
            bindings.commit(w.id,1,w.actor.key(),actualId,null);
            return existing;
        }
        w.files.access.requireWrite(w.use,w.target);
        var key=w.use.key(w.actor,actualId);
        try {
            var event=bindings.bind(w.id,1,w.actor,key,ImageUse.owner(key),w.use.code(),w.target,w.upload,null);
            return event==null || event.current()==null ? w.icon : event.current().refId();
        } catch (org.springframework.dao.EmptyResultDataAccessException | IllegalStateException ex) {
            throw new Problem(409,"FileStateConflict");
        }
    }

    public static boolean supplied() {
        return request().getAttribute(KEY) instanceof Write w && w.supplied;
    }

    static final class Problem extends RuntimeException {
        final int status;
        Problem(int status,String code) { super(code); this.status=status; }
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem error) {
        return ResponseEntity.status(error.status).header("Cache-Control","no-store")
                .body(Map.of("code",error.getMessage(),"message","文件操作未完成"));
    }
}
