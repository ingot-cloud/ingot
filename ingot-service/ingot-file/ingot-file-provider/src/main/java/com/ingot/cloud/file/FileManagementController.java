package com.ingot.cloud.file;

import java.util.*;

import com.ingot.framework.audit.AuditMode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ingot.cloud.file.api.FileProtocol.*;
import com.ingot.framework.security.config.annotation.web.configuration.Permit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.ingot.cloud.file.FileController.*;
import static com.ingot.cloud.file.FileFailure.*;
import static com.ingot.cloud.file.api.FileManagement.*;

/**
 * <p>仅发布 FC1 平台白名单端点。匿名访问只接受当前公开版本。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name={"ingot.file.enabled","ingot.file.business.enabled","ingot.file.management-enabled"},havingValue="true")
class FileManagementController {
    private final FileConfiguration.Identity identity;
    private final ManagementGate gate;
    private final FileData data;
    private final FileDirectory directory;
    private final FileManagementWrites writes;
    private final ManagedContent content;
    private final GovernanceQueries queries;
    private final FilePolicies policies;
    private final FileStorages spaces;
    private static final String ROOT="/v1/platform";

    @GetMapping({ROOT+"/files",ROOT+"/files/statistics",ROOT+"/trash"})
    Object list(HttpServletRequest req,@RequestParam Map<String,String> query) {
        var auth=gate.check(identity.current(),OBJECT);
        return ok(directory.list(auth,query,req.getRequestURI().endsWith("/trash"),req.getRequestURI().endsWith("/statistics")));
    }
    @GetMapping(ROOT+"/files/{id}")
    Object file(@PathVariable String id) { return ok(content.detail(identity.current(),id)); }
    @GetMapping(ROOT+"/files/{id}/references")
    Object references(@PathVariable String id,@RequestParam Map<String,String> query) {
        return ok(content.list(identity.current(),id,query));
    }
    @GetMapping(ROOT+"/files/{id}/{op:preview|download}")
    ResponseEntity<Void> read(@PathVariable String id,@PathVariable String op,@RequestParam String refId,
            HttpServletRequest req) {
        Size size=previewSize(req);
        input(req.getParameterMap().size()==(size==null?1:2) && req.getParameterValues("refId").length==1);
        return redirect(content.issue(identity.current(),req,id,op,refId,size));
    }
    @Permit
    @RequestMapping(path="/inner/file/v1/public/{publicId}/{version}",method={RequestMethod.GET,RequestMethod.HEAD})
    ResponseEntity<Void> published(@PathVariable String publicId,@PathVariable String version,HttpServletRequest req) {
        return redirect(content.published(req,publicId,version));
    }
    @GetMapping(ROOT+"/policies")
    Object policies(@RequestParam Map<String,String> q) { return ok(policies.list(gate.check(identity.current(),POLICY),q)); }
    @GetMapping(ROOT+"/policies/{id}")
    Object policy(@PathVariable String id) {
        var auth=gate.check(identity.current(),POLICY);
        auth.require("read",null);
        var policy=FilePolicies.find(data,id,false);
        access(auth.until().isAfter(data.fileClock.instant()));
        return ok(policy.view(auth,true));
    }
    @PostMapping(ROOT+"/policies/{id}/preview")
    Object preview(@PathVariable String id,@RequestBody ObjectNode body) { return ok(writes.preview(identity.current(),id,body)); }
    @PatchMapping(ROOT+"/policies/{id}")
    Object policy(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"policy",id,key,body));
    }
    @PatchMapping(ROOT+"/files/{id}")
    Object patch(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"patch",id,key,body));
    }
    @PostMapping(ROOT+"/files/{id}/actions")
    Object actions(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"actions",id,key,body));
    }
    @PostMapping(ROOT+"/files/batch")
    Object batch(@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"batch","batch",key,body));
    }
    @GetMapping(ROOT+"/audits")
    Object audits(@RequestParam Map<String,String> q, HttpServletResponse response) {
        var page = queries.audit(identity.current(),q);
        response.setHeader(AuditMode.RESPONSE_HEADER, data.audit.mode().name());
        return ok(page);
    }
    @GetMapping(ROOT+"/storages")
    Object storage(@RequestParam Map<String,String> q) { return ok(spaces.list(identity.current(),q,false)); }
    @GetMapping(ROOT+"/quotas")
    Object quotas(@RequestParam Map<String,String> q) { return ok(spaces.list(identity.current(),q,true)); }
    @PostMapping(ROOT+"/storages")
    Object createStorage(@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"storageCreate","storages",key,body));
    }
    @PatchMapping(ROOT+"/storages/{id}")
    Object updateStorage(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"storageUpdate",id,key,body));
    }
    @PutMapping(ROOT+"/storages/{id}/quota")
    Object quota(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"quota",id,key,body));
    }
    @PostMapping(ROOT+"/storages/{id}/migrations")
    Object migrate(@PathVariable String id,@RequestHeader("Idempotency-Key") String key,@RequestBody ObjectNode body) {
        return ok(writes.change(identity.current(),"migrate",id,key,body));
    }
    @GetMapping(ROOT+"/jobs/{id}")
    Object job(@PathVariable String id) { return ok(queries.job(identity.current(),id)); }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> error(Exception error,HttpServletResponse response) { return FileController.failure(error,response); }
}
