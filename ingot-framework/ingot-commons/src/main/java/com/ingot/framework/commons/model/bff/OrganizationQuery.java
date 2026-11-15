package com.ingot.framework.commons.model.bff;

/**
 * <p>查询当前账号的其他有效组织，分页与搜索不改变当前身份。</p>
 * @author jy
 * @since 1.0.0
 * @param page 从一开始的页码
 * @param pageSize 每页数量，默认二十
 * @param keyword 组织名称关键字，可空
 */
public record OrganizationQuery(Integer page, Integer pageSize, String keyword) {
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_KEYWORD_LENGTH = 100;

    /** 统一默认值并拒绝无界分页和搜索。 */
    public OrganizationQuery {
        page = page == null ? 1 : page;
        pageSize = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
        keyword = keyword == null ? "" : keyword.strip();
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE || keyword.length() > MAX_KEYWORD_LENGTH)
            throw new IllegalArgumentException("组织查询参数不合法");
    }
}
