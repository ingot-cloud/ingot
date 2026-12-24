package com.ingot.cloud.iam.application.session;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ingot.cloud.iam.domain.catalog.ActionMatchMode;
import com.ingot.cloud.iam.domain.catalog.MenuAccessMode;
import com.ingot.cloud.iam.domain.catalog.MenuKind;
import com.ingot.cloud.iam.application.catalog.model.MenuNode;
import com.ingot.cloud.iam.domain.catalog.MenuRouteParam;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>验证开放菜单仍受应用边界约束，空目录不展示，有子页时保留祖先。</p>
 *
 * @author jy
 * @since 1.0.0
 */
class SessionMenuAssemblerTest {

    @Test
    void eitherAuditPermissionOpensOnePlatformPage() {
        var rows = List.of(page(3, 2, null, MenuAccessMode.ACTION, ActionMatchMode.ANY));
        var required = List.of("iam-platform:authorization-audit:read", "iam-platform:file-audit:read");
        var bindings = Map.of(3L, required);
        assertTrue(SessionMenuAssembler.assemble(rows, Set.of(2L), Set.of(), bindings).isEmpty());
        for (var actions : List.of(Set.of(required.getFirst()), Set.of(required.getLast()), Set.copyOf(required))) {
            assertEquals(1, SessionMenuAssembler.assemble(rows, Set.of(2L), actions, bindings).size());
        }
    }

    @Test
    void hiddenParameterizedPageRemainsAuthorizedAndReceivesStableRouteName() {
        var row = new SessionMenuAssembler.MenuRow(4, 2, null, "详情", MenuKind.PAGE, "/orders/", "orders.detail",
                null, null, 0, ActionMatchMode.ANY, MenuAccessMode.ACTION, true, true, true,
                List.of(new MenuRouteParam("a", "编号"), new MenuRouteParam("b", "类型")));
        assertTrue(SessionMenuAssembler.assemble(List.of(row), Set.of(2L), Set.of(),
                Map.of(4L, List.of("orders:read"))).isEmpty());
        var granted = SessionMenuAssembler.assemble(List.of(row), Set.of(2L), Set.of("orders:read"),
                Map.of(4L, List.of("orders:read"))).getFirst();
        assertEquals("/orders/:a/:b", granted.path());
        assertEquals("iam-menu-4", granted.routeName());
        assertTrue(granted.hidden()); assertTrue(granted.isCache()); assertTrue(granted.props());
    }

    @Test
    void openPageOfInaccessibleAppIsHidden() {
        SessionMenuAssembler.MenuRow open = page(1, 9, null, MenuAccessMode.OPEN, ActionMatchMode.ANY);
        List<MenuNode> nodes = SessionMenuAssembler.assemble(List.of(open), Set.of(2L), Set.of(), Map.of());
        assertTrue(nodes.isEmpty());
    }

    @Test
    void openPageOfAccessibleAppIsVisibleWithoutAction() {
        SessionMenuAssembler.MenuRow open = page(1, 2, null, MenuAccessMode.OPEN, ActionMatchMode.ANY);
        List<MenuNode> nodes = SessionMenuAssembler.assemble(List.of(open), Set.of(2L), Set.of(), Map.of());
        assertEquals(1, nodes.size());
        assertEquals("1", nodes.getFirst().id());
        assertEquals(MenuKind.PAGE, nodes.getFirst().kind());
    }

    @Test
    void actionPageRequiresMatchingCodes() {
        SessionMenuAssembler.MenuRow protectedPage = page(3, 2, null, MenuAccessMode.ACTION, ActionMatchMode.ALL);
        List<MenuNode> missing = SessionMenuAssembler.assemble(List.of(protectedPage), Set.of(2L),
                Set.of("iam-tenant:member:read"), Map.of(3L, List.of("iam-tenant:member:read", "iam-tenant:member:update")));
        assertTrue(missing.isEmpty());
        List<MenuNode> granted = SessionMenuAssembler.assemble(List.of(protectedPage), Set.of(2L),
                Set.of("iam-tenant:member:read", "iam-tenant:member:update"),
                Map.of(3L, List.of("iam-tenant:member:read", "iam-tenant:member:update")));
        assertEquals(1, granted.size());
    }

    @Test
    void emptyDirectoryIsHiddenAndAncestorKeptWhenChildPageVisible() {
        SessionMenuAssembler.MenuRow empty = directory(10, 2, null);
        SessionMenuAssembler.MenuRow parent = directory(11, 2, null);
        SessionMenuAssembler.MenuRow child = page(12, 2, 11L, MenuAccessMode.ACTION, ActionMatchMode.ANY);
        List<MenuNode> nodes = SessionMenuAssembler.assemble(List.of(empty, parent, child), Set.of(2L),
                Set.of("iam-tenant:member:read"), Map.of(12L, List.of("iam-tenant:member:read")));
        assertEquals(1, nodes.size());
        assertEquals("11", nodes.getFirst().id());
        assertEquals(MenuKind.DIRECTORY, nodes.getFirst().kind());
        assertEquals(1, nodes.getFirst().children().size());
        assertEquals("12", nodes.getFirst().children().getFirst().id());
    }

    @Test
    void fileCenterRequiresAVisiblePageAndTrashRequiresBothPermissions() {
        var center = new SessionMenuAssembler.MenuRow(131399, 2, null, "文件中心", MenuKind.DIRECTORY,
                "/platform/file-center", "layout.main", null, null, 0, ActionMatchMode.ANY, MenuAccessMode.ACTION);
        var rows = List.of(center, page(131400, 2, 131399L, MenuAccessMode.ACTION, ActionMatchMode.ANY),
                page(131403, 2, 131399L, MenuAccessMode.ACTION, ActionMatchMode.ALL));
        String read = "iam-platform:file-object:read";
        String trash = "iam-platform:file-object:trash";
        var bindings = Map.of(131399L, List.of(read, trash), 131400L, List.of(read), 131403L, List.of(read, trash));
        assertTrue(SessionMenuAssembler.assemble(rows, Set.of(2L), Set.of(), bindings).isEmpty());
        assertTrue(SessionMenuAssembler.assemble(rows, Set.of(2L), Set.of(trash), bindings).isEmpty());
        assertEquals(1, SessionMenuAssembler.assemble(rows, Set.of(2L), Set.of(read), bindings)
                .getFirst().children().size());
        assertEquals(2, SessionMenuAssembler.assemble(rows, Set.of(2L), Set.of(read, trash), bindings)
                .getFirst().children().size());
    }

    private static SessionMenuAssembler.MenuRow page(long id, long appId, Long parentId, MenuAccessMode access,
                                                     ActionMatchMode match) {
        return new SessionMenuAssembler.MenuRow(id, appId, parentId, "页" + id, MenuKind.PAGE, "/p" + id, null,
                null, null, (int) id, match, access);
    }

    private static SessionMenuAssembler.MenuRow directory(long id, long appId, Long parentId) {
        return new SessionMenuAssembler.MenuRow(id, appId, parentId, "目录" + id, MenuKind.DIRECTORY, null, null,
                null, null, (int) id, ActionMatchMode.ANY, MenuAccessMode.OPEN);
    }
}
