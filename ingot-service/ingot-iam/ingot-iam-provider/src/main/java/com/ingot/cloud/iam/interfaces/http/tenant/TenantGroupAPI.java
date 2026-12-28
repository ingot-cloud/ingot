package com.ingot.cloud.iam.interfaces.http.tenant;

import com.ingot.cloud.iam.application.group.GroupService;
import com.ingot.cloud.iam.application.shared.IamPages;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.cloud.iam.application.shared.model.CreatedResource;
import com.ingot.cloud.iam.application.group.model.GroupDraft;
import com.ingot.cloud.iam.application.group.model.GroupRecord;
import com.ingot.cloud.iam.application.group.model.GroupUpdateInput;
import com.ingot.framework.commons.model.iam.PageResponse;
import com.ingot.cloud.iam.application.shared.model.Preview;
import com.ingot.cloud.iam.application.shared.model.ReferenceImpactPreview;
import com.ingot.cloud.iam.application.catalog.model.ResourceDetail;
import com.ingot.framework.commons.model.support.R;
import com.ingot.framework.commons.model.support.RShortcuts;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import com.ingot.cloud.iam.application.authorization.read.IamReadOnlyRequest;
import com.ingot.cloud.iam.domain.catalog.CatalogRecordView;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>提供租户静态用户组，修改后重验委派派生授权。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@RestController
@Tag(name = "IAM 租户用户组")
@RequestMapping("/v1/tenant/groups")
@RequiredArgsConstructor
public class TenantGroupAPI implements RShortcuts {
    private final GroupService groups;
    private final com.ingot.cloud.iam.application.organization.OrganizationMemberQueryService memberPicker;

    /**
     * 分页列出租户用户组。
     *
     * @param page 页码
     * @param pageSize 页大小
     * @param name 组名包含匹配，可空
     * @param view 用户组视图，默认完整记录
     * @return 组页
     */
    @Operation(summary = "用户组列表")
    @IamReadOnlyRequest(tenantPermissionsOnly = true)
    @GetMapping
    public R<?> list(
            @RequestParam(defaultValue = "" + IamPages.DEFAULT_PAGE) int page,
            @RequestParam(defaultValue = "" + IamPages.DEFAULT_SIZE) int pageSize,
            @RequestParam(required = false) String name,
            @RequestParam(defaultValue = CatalogRecordView.VALUE_CATALOG) String view) {
        CatalogRecordView recordView;
        try {
            recordView = CatalogRecordView.getEnum(view);
        } catch (IllegalArgumentException exception) {
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        }
        return recordView == CatalogRecordView.SUMMARY
                ? ok(groups.listSummaries(AuthorizationDomain.TENANT, page, pageSize, name))
                : ok(groups.list(AuthorizationDomain.TENANT, page, pageSize, name));
    }

    /** 按当前可披露范围分页读取直接成员，用于组织成员对话框已选栏。 */
    @com.ingot.cloud.iam.application.authorization.read.IamReadOnlyRequest
    @GetMapping("/{id}/members")
    @Operation(summary = "组织组直接成员")
    public R<com.ingot.framework.commons.model.iam.PageResponse<com.ingot.cloud.iam.application.organization.model.MemberRecord>> members(
            @PathVariable String id, @RequestParam(defaultValue = "" + IamPages.DEFAULT_PAGE) int page,
            @RequestParam(defaultValue = "" + IamPages.DEFAULT_SIZE) int pageSize) {
        return ok(memberPicker.groupMembers(id, page, pageSize));
    }

    /**
     * 分页读取组的有效成员，含部门来源实时展开，并标出直接与部门来源。
     *
     * @param id 组 ID
     * @param page 页码
     * @param pageSize 页大小
     * @param name 显示名包含匹配，可空
     * @return 有效成员页
     */
    @IamReadOnlyRequest(tenantPermissionsOnly = true)
    @GetMapping("/{id}/effective-members")
    @Operation(summary = "组织组有效成员")
    public R<PageResponse<com.ingot.cloud.iam.application.group.model.GroupEffectiveMemberRecord>> effectiveMembers(
            @PathVariable String id, @RequestParam(defaultValue = "" + IamPages.DEFAULT_PAGE) int page,
            @RequestParam(defaultValue = "" + IamPages.DEFAULT_SIZE) int pageSize,
            @RequestParam(required = false) String name) {
        return ok(memberPicker.effectiveMembers(id, page, pageSize, name));
    }

    /**
     * 创建租户用户组。
     *
     * @param input 组草稿
     * @return 新组 ID
     */
    @Operation(summary = "创建用户组")
    @PostMapping
    public R<CreatedResource> create(@Valid @RequestBody GroupDraft input) {
        return ok(groups.create(AuthorizationDomain.TENANT, input));
    }

    /**
     * 读取租户用户组。
     *
     * @param id 组 ID
     * @return 组详情
     */
    @Operation(summary = "用户组详情")
    @GetMapping("/{id}")
    public R<ResourceDetail<GroupRecord>> get(@PathVariable String id) {
        return ok(groups.get(AuthorizationDomain.TENANT, id));
    }

    /**
     * 替换租户用户组。
     *
     * @param id 组 ID
     * @param input 完整内容
     * @return 替换后详情
     */
    @Operation(summary = "替换用户组")
    @PutMapping("/{id}")
    public R<ResourceDetail<GroupRecord>> replace(@PathVariable String id, @Valid @RequestBody GroupUpdateInput input) {
        return ok(groups.replace(AuthorizationDomain.TENANT, id, input));
    }

    /**
     * 删除未被引用的租户用户组。
     *
     * @param id 组 ID
     * @return 删除前版本
     */
    @Operation(summary = "删除未引用用户组")
    @DeleteMapping("/{id}")
    public R<CreatedResource> delete(@PathVariable String id) {
        return ok(groups.delete(AuthorizationDomain.TENANT, id));
    }

    /**
     * 预览组引用影响，无写入。
     *
     * @param id 组 ID
     * @param input 待保存内容
     * @return 引用影响
     */
    @Operation(summary = "预览组引用影响")
    @PostMapping("/{id}/preview")
    public R<Preview<ReferenceImpactPreview>> preview(@PathVariable String id,
                                                      @Valid @RequestBody GroupUpdateInput input) {
        return ok(groups.preview(AuthorizationDomain.TENANT, id, input));
    }
}
