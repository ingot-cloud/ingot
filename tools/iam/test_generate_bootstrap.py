"""校验冷启动种子在已有保留号被占用时不会硬撞主键。"""

import unittest
import json
import re

from generate_bootstrap import (ACTION_BASE, MENU_BASE, DEVELOPER_ACTIONS, DEVELOPER_APPLICATION,
                                NESTED_DIRECTORY_VIEW_PATH, ROOT, ROUTES, TENANT_MENUS, collect,
                                collect_actions, menu_path, reserved_id, SECURITY_APPLICATION,
                                SECURITY_RESOURCES, MEMBER_APPLICATION, MEMBER_MENUS, PAGE_ICONS)


class ReservedIdTest(unittest.TestCase):
    def test_prefers_free_reserved_number(self):
        expression = reserved_id('iam_action', ACTION_BASE + 18, ACTION_BASE, MENU_BASE)
        self.assertIn(f"SELECT {ACTION_BASE + 18} FROM DUAL", expression)
        self.assertIn("taken.id = 120018", expression)
        self.assertIn(f"taken.id >= {ACTION_BASE} AND taken.id < {MENU_BASE}", expression)

    def test_generated_purge_action_falls_back_when_preferred_id_is_taken(self):
        from pathlib import Path
        import generate_bootstrap
        sql = Path(generate_bootstrap.TARGET).read_text()
        self.assertIn("iam-platform:application:purge", sql)
        block = sql.split("iam-platform:application:purge", 1)[0].rsplit("INSERT INTO iam_action", 1)[1]
        self.assertIn("COALESCE(", block)
        self.assertIn("taken.id = 120018", block)

    def test_client_operation_codes_match_the_existing_auth_guards(self):
        api = ROOT / 'ingot-service/ingot-auth/ingot-auth-provider/src/main/java/com/ingot/cloud/auth/web/DevClientAPI.java'
        model = ROOT / 'ingot-framework/ingot-commons/src/main/java/com/ingot/framework/commons/model/iam/DeveloperResources.java'
        definitions = dict(re.findall(r'String (\w+) = APPLICATION \+ "([^"]+)";', model.read_text()))
        guards = set(re.findall(r'require\(DeveloperResources\.(CLIENT_\w+)\)', api.read_text()))
        self.assertEqual(6, len(guards))
        self.assertEqual(set(DEVELOPER_ACTIONS['oauth-client']),
                         {DEVELOPER_APPLICATION + definitions[guard] for guard in guards})

    def test_social_and_allocation_codes_match_their_application(self):
        routes = json.loads(ROUTES.read_text())
        catalog = collect(routes)
        for resource in ('social-config', 'id-allocation'):
            expected = {route['action'] for route in routes
                        if (route.get('action') or '').startswith(f'{DEVELOPER_APPLICATION}:{resource}:')}
            self.assertEqual(4, len(expected))
            self.assertEqual(expected, catalog[DEVELOPER_APPLICATION][resource])
            self.assertNotIn(resource, catalog['iam-platform'])
        all_codes = [code for app in catalog.values() for codes in app.values() for code in codes]
        self.assertEqual(len(all_codes), len(set(all_codes)))
        self.assertTrue(all('*' not in code for code in all_codes))

    def test_security_exact_codes_and_page_urls_are_complete(self):
        catalog = collect(json.loads(ROUTES.read_text()))
        resources = catalog[SECURITY_APPLICATION]
        self.assertEqual(SECURITY_RESOURCES, set(resources))
        self.assertEqual({'platform-security:jwt-key:' + op for op in ('read', 'rotate', 'revoke')}, resources['jwt-key'])
        self.assertEqual(24, sum(len(codes) for codes in resources.values()))
        self.assertEqual('/security/jwt-keys', menu_path('security.jwt.keys'))
        self.assertTrue(all(code.startswith(SECURITY_APPLICATION + ':') for codes in resources.values() for code in codes))
        self.assertTrue(SECURITY_RESOURCES.isdisjoint(catalog['iam-platform']))
        self.assertEqual('/security/credential-policies', menu_path('security.credential.policies'))
        self.assertEqual('/platform/settings/dictionaries', menu_path('platform.settings.dictionaries'))
        self.assertEqual('/org/iam/members/root', menu_path('org.iam.members.root'))

    def test_member_catalog_and_controllers_use_the_same_exact_operations(self):
        source = ROOT / 'ingot-framework/ingot-commons/src/main/java/com/ingot/framework/commons/model/iam/MemberAdminResources.java'
        definitions = dict(re.findall(r'String (\w+) = APPLICATION \+ "([^"]+)";', source.read_text()))
        catalog = collect(json.loads(ROUTES.read_text()))[MEMBER_APPLICATION]
        self.assertEqual({'user', 'role', 'permission'}, set(catalog))
        expected = set().union(*catalog.values())
        self.assertEqual(25, len(expected))
        self.assertEqual(expected, {MEMBER_APPLICATION + suffix for suffix in definitions.values()})
        api = ROOT / 'ingot-service/ingot-member/ingot-member-provider/src/main/java/com/ingot/cloud/member/web/v1/platform'
        checked = set()
        for controller in api.glob('Member*API.java'):
            body = controller.read_text()
            checked.update(re.findall(r'MemberAdminResources\.(\w+)', body))
        self.assertEqual(set(definitions), checked & definitions.keys())
        _, root, icon, pages = MEMBER_MENUS[0]
        self.assertEqual(('/member', 'ep:iphone'), (menu_path(root), icon))
        self.assertEqual(
            [('/member/users', 'ep:user'), ('/member/roles', 'ep:avatar'),
             ('/member/permissions', 'ep:key')],
            [(menu_path(key), PAGE_ICONS[key]) for _, key, _ in pages],
        )

    def test_tenant_members_directory_nests_member_and_department_pages(self):
        organization = TENANT_MENUS[0]
        self.assertEqual('org.iam.organization', organization[1])
        folder = organization[3][0]
        self.assertEqual(('成员与部门', 'org.iam.members.root'), folder[:2])
        self.assertEqual(
            [('成员', 'org.iam.members'), ('部门', 'org.iam.departments')],
            [(name, key) for name, key, _ in folder[3]],
        )
        self.assertEqual(
            {'iam-tenant:member:read', 'iam-tenant:department:read'},
            collect_actions([folder]),
        )
        self.assertEqual('layout.simple', NESTED_DIRECTORY_VIEW_PATH)


if __name__ == '__main__':
    unittest.main()
