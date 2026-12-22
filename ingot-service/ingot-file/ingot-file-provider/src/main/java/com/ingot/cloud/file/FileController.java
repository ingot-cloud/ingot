package com.ingot.cloud.file;

import java.util.*;

import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.file.FileClient;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.bind.ServletRequestBindingException;

/**
 * <p>FC1 的控制入口只返回 JSON 或站点内部跳转指令。</p>
 * @author jy
 * @since 1.0.0
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name="ingot.file.enabled",havingValue="true")
class FileController {
    private final FileConfiguration.Identity identity;
    private final Uploads uploads;
    private final Transfers transfers;
    private final FileReads reads;
    private final FileEvents events;
    private final java.util.Optional<FileManagementWrites> governance;

    @Permit
    @PostMapping(FileClient.EVENTS)
    Object event(@RequestHeader("X-FC-Caller") String caller, @RequestHeader("X-FC-Time") long time,
                 @RequestHeader("X-FC-Nonce") String nonce, @RequestHeader("X-FC-Signature") String signature,
                 @RequestBody byte[] payload) throws java.io.IOException {
        FileFailure.input(payload.length<=65536);
        return ok(events.receive(new FileClient.Proof(caller,time,nonce,signature),payload));
    }

    @PostMapping("/v1/uploads")
    Object create(@RequestHeader("Idempotency-Key") String request,@RequestBody UploadInput input) {
        return ok(uploads.create(identity.current(),request,input));
    }
    @GetMapping("/v1/uploads")
    Object pending(@RequestParam Map<String,String> query) { return ok(uploads.list(identity.current(),query)); }

    @GetMapping("/v1/uploads/{id}")
    Object status(@PathVariable String id) {
        var row=uploads.lookup(identity.current(),id);
        if (MultipartUploads.multi(row.input())) return ok(uploads.detail(row));
        return ok(new UploadStatus(row.view(),row.input().size(),row.input().sha256()));
    }

    record UploadStatus(@com.fasterxml.jackson.annotation.JsonUnwrapped Upload upload,
                        @com.fasterxml.jackson.databind.annotation.JsonSerialize(using=FileConfiguration.ByteCountSerializer.class)
                        long declaredBytes,String declaredSha256) {}

    @DeleteMapping("/v1/uploads/{id}")
    Object cancel(@PathVariable String id,@RequestHeader("Idempotency-Key") String request) {
        return ok(uploads.cancel(identity.current(),request,id));
    }

    @PostMapping("/v1/uploads/{id}/complete")
    Object complete(@PathVariable String id,@RequestHeader("Idempotency-Key") String request,
                    @RequestBody com.fasterxml.jackson.databind.node.ObjectNode body) {
        return ok(uploads.completeRequest(identity.current(),request,id,body));
    }

    @GetMapping("/v1/operations/{id}")
    Object operation(@PathVariable String id) {
        Actor actor=identity.current();
        Object status=governance.map(service->service.lookup(actor,id)).orElse(null);
        return ok(status!=null?status:uploads.operation(actor,id));
    }

    @PostMapping("/v1/thumbnails/batch")
    ResponseEntity<Void> thumbnails(@RequestBody Batch batch,HttpServletRequest req) {
        return redirect(reads.authorize(req,identity.current(),"THUMBNAIL",batch.refIds(),batch.size()));
    }

    static Size previewSize(HttpServletRequest request) {
        String[] values=request.getParameterValues("size");
        if (values==null) return null;
        FileFailure.input(values.length==1);
        try { return Size.valueOf(values[0]); }
        catch (IllegalArgumentException invalid) { throw new FileFailure(400,"InvalidArgument"); }
    }

    @GetMapping("/v1/references/{id}/{action:preview|download}")
    ResponseEntity<Void> read(@PathVariable String id,@PathVariable String action,
                              HttpServletRequest req) {
        Size size=previewSize(req);
        FileFailure.input(req.getParameterMap().isEmpty() ||
                (action.equals("preview") && size!=null && req.getParameterMap().size()==1 && req.getParameterValues("size").length==1));
        return redirect(reads.authorize(req,identity.current(),action.toUpperCase(Locale.ROOT),List.of(id),size));
    }

    @PostMapping("/inner/file/v1/transfer-checks")
    ResponseEntity<Void> check(HttpServletRequest req) {
        String ticket=uploads.check(identity.current(),req);
        return ResponseEntity.ok().contentLength(0).header("Cache-Control","private, no-store").header("X-FC-Permit",ticket).build();
    }

    @Permit
    @PutMapping("/inner/file/v1/transfers/{token}")
    Object receive(@PathVariable String token,HttpServletRequest req) throws Exception {
        FileFailure.access(FileEntry.isDataRequest(req));
        // 预检已经从全局八路取得名额，不允许在消费之前二次排队或遗留许可。
        try (var lease=transfers.receiving(req,token)) {
            return ok(uploads.receive(lease,req));
        }
    }

    @Permit
    // 安全映射按显式方法注册。HEAD 也必须进入同一个一次性票据校验。
    @RequestMapping(path="/inner/file/v1/transfers/{token}",method={RequestMethod.GET,RequestMethod.HEAD})
    void consume(@PathVariable String token,HttpServletRequest req,HttpServletResponse response) throws Exception {
        response.setHeader("Cache-Control","private, no-store");
        FileFailure.access(FileEntry.isDataRequest(req));
        reads.stream(transfers.consume(req,token),response);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> error(Exception ex,HttpServletResponse response) {
        return failure(ex,response);
    }
    static ResponseEntity<?> failure(Exception ex,HttpServletResponse response) {
        if (response.isCommitted()) return null;
        FileFailure failure;
        if (ex instanceof FileFailure f) failure=f;
        else if (ex instanceof ServletRequestBindingException || ex instanceof org.springframework.http.converter.HttpMessageNotReadableException
                || ex instanceof org.springframework.beans.TypeMismatchException || ex instanceof IllegalArgumentException)
            failure=new FileFailure(400,"InvalidArgument");
        else {
            log.warn("文件请求失败，异常类型 {}",ex.getClass().getSimpleName());
            failure=new FileFailure(503,"FileUnavailable");
        }
        var builder=ResponseEntity.status(failure.status).header("Cache-Control","private, no-store");
        if (failure.status==429) builder.header("Retry-After","2");
        Object detail=failure.suggested==null?Map.of():Map.of("suggestedMaxItems",failure.suggested);
        return builder.body(Map.of("code",failure.code,"message",failure.status==404?"文件不存在或不可访问":"文件请求未完成","data",detail));
    }

    static ResponseEntity<Void> redirect(String path) {
        return ResponseEntity.ok().header("X-Accel-Redirect",path).build();
    }
    static ResponseEntity<?> ok(Object data) {
        return ResponseEntity.ok().header("Cache-Control","private, no-store").body(Map.of("code","S0200","message","Success","data",data));
    }
}
