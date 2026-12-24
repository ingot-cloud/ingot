#!/usr/bin/env python3
"""校验 IAM 阶段契约引用、隔离路径及发布快照；不替代完整 OpenAPI 规范验证器。"""
import copy
import json
import re
import unittest

from build_contract import CONTRACT, ROOT, build, validate_references

CONTROLLERS = ROOT / 'ingot-service/ingot-iam/ingot-iam-provider/src/main/java/com/ingot/cloud/iam/interfaces/http'
FILE_MANAGEMENT = ROOT / 'ingot-service/ingot-file/ingot-file-api/src/main/java/com/ingot/cloud/file/api/FileManagement.java'
CLASS_MAPPING = re.compile(
    r'@RequestMapping\s*\(\s*(?:value\s*=\s*)?["\']([^"\']+)["\']')
METHOD_MAPPING = re.compile(
    r'@(Get|Post|Put|Patch|Delete)Mapping(?:\s*\(\s*(?:value\s*=\s*)?["\']([^"\']+)["\'])?')
UNTYPED_ENVELOPES = {'RJson', 'RVoid'}


def normalize_path(path):
    return re.sub(r'\{[^}]+\}', '{}', path)


def join_path(prefix, suffix):
    if not suffix:
        return prefix
    if prefix.endswith('/') and suffix.startswith('/'):
        return prefix[:-1] + suffix
    if not suffix.startswith('/'):
        return prefix.rstrip('/') + '/' + suffix
    return prefix + suffix


def controller_operations():
    operations = set()
    for path in sorted(CONTROLLERS.rglob('*.java')):
        text = path.read_text()
        if not re.search(r'@(?:RestController|Controller)\b', text):
            continue
        for constant, value in re.findall(r'static final String (\w+_PATH) = "([^"]+)";', text):
            text = text.replace('(' + path.stem + '.' + constant + ')', '("' + value + '")')
            text = text.replace('(' + constant + ')', '("' + value + '")')
        # 共享常量可直接标注在方法上。仅跳过已解析且全部属于内网的映射。
        if '@PostMapping(FileManagement.SHARE_AUTHORITY)' in text:
            constant = re.search(r'String\s+SHARE_AUTHORITY\s*=\s*"([^"]+)"', FILE_MANAGEMENT.read_text())
            text = text.replace('(FileManagement.SHARE_AUTHORITY)', '("' + constant.group(1) + '")')
            mappings = METHOD_MAPPING.findall(text)
            if ('@RequestMapping' not in text and mappings
                    and all(route.startswith('/inner/') for _, route in mappings)):
                continue
        class_match = CLASS_MAPPING.search(text)
        if class_match is None:
            raise AssertionError(f'missing class RequestMapping: {path}')
        prefix = class_match.group(1)
        if prefix.startswith('/inner/'):
            continue
        for method, suffix in METHOD_MAPPING.findall(text):
            operations.add((normalize_path(join_path(prefix, suffix)), method.lower()))
    return operations


class ContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.schemas = json.loads((CONTRACT / 'schemas.json').read_text())['components']['schemas']
        cls.document = build(cls.schemas)
        cls.route_items = json.loads((CONTRACT / 'routes.json').read_text())
        cls.routes = {route['operationId']: bool(route.get('implemented'))
                      for route in cls.route_items}
        cls.by_id = {route['operationId']: route for route in cls.route_items}

    def test_published_snapshot_is_reproducible(self):
        self.assertEqual(self.document, json.loads((CONTRACT / 'openapi.json').read_text()))

    def test_all_references_resolve_and_dangling_refs_fail(self):
        validate_references(self.document)
        broken = copy.deepcopy(self.document)
        del broken['components']['schemas']['FieldPolicyInput']
        with self.assertRaises(KeyError):
            validate_references(broken)

    def test_domain_is_bound_to_route_not_request_query(self):
        implemented = 0
        for path, methods in self.document['paths'].items():
            self.assertNotIn('{domain}', path)
            for operation in methods.values():
                self.assertIn('x-runtime-implemented', operation)
                self.assertIsInstance(operation['x-runtime-implemented'], bool)
                self.assertEqual(operation['x-runtime-implemented'], self.routes[operation['operationId']])
                if operation['x-runtime-implemented']:
                    implemented += 1
                self.assertEqual([{'bearerAuth': []}], operation['security'])
                for parameter in operation.get('parameters', []):
                    self.assertNotEqual('tenantId', parameter['name'])
                if '/tenant/' in path or path.startswith('/v1/directory/'):
                    self.assertEqual('TENANT', operation['x-iam-domain'])
                    action = operation['x-iam-action']
                    if action is None:
                        self.assertTrue(path in ('/v1/tenant/delegations/mine', '/v1/tenant/member-picker/browse')
                                        or path.startswith(('/v1/tenant/downloads', '/v1/tenant/members/workbook')))
                        if path == '/v1/tenant/member-picker/browse':
                            scene = next(parameter for parameter in operation['parameters'] if parameter['name'] == 'scene')
                            self.assertTrue(scene['required'])
                            self.assertEqual(['MEMBER', 'DEPARTMENT_LEADER', 'ASSIGNMENT'], scene['schema']['enum'])
                    else:
                        self.assertTrue(action.startswith('iam-tenant:'))
                elif '/platform/' in path:
                    self.assertEqual('PLATFORM', operation['x-iam-domain'])
                    self.assertTrue(operation['x-iam-action'].startswith(('iam-platform:', 'platform-developer:')))
                else:
                    self.assertEqual('CURRENT', operation['x-iam-domain'])
                    self.assertTrue(path.startswith(('/v1/me/', '/v1/assets/')))
        self.assertEqual(sum(1 for flag in self.routes.values() if flag), implemented)

    def test_authorization_audit_filters_and_internal_error_are_explicit(self):
        for domain in ('platform', 'tenant'):
            operation = self.document['paths'][f'/v1/{domain}/authorization/audits']['get']
            parameters = {item['name']: item for item in operation['parameters']}
            self.assertEqual({'limit', 'cursor', 'actorMemberId', 'targetType', 'targetId', 'changeType', 'from', 'until'}, set(parameters))
            self.assertEqual(100, parameters['limit']['schema']['maximum'])
            self.assertEqual('#/components/schemas/RAuditCursorPage', operation['responses']['200']['content']['application/json']['schema']['$ref'])
            self.assertTrue(all(not item['required'] for item in parameters.values()))
            for point in ('from', 'until'):
                self.assertEqual('date-time', parameters[point]['schema']['format'])
            self.assertEqual(['S0500'], operation['responses']['500']['content']['application/json']['schema']['properties']['code']['enum'])
            self.assertIn('400', operation['responses'])
            self.assertIn('403', operation['responses'])

    def test_policy_updates_require_version(self):
        self.assertIn('expectedVersion', self.schemas['FieldPolicyInput']['required'])
        self.assertIn('policy', self.schemas['FieldPolicyInput']['required'])
        self.assertNotIn('expectedVersion', self.schemas['FieldPolicyDraft']['properties'])

    def test_operations_use_concrete_response_envelope_and_explicit_errors(self):
        envelopes = self.document['components']['schemas']
        for methods in self.document['paths'].values():
            for operation in methods.values():
                responses = operation['responses']
                for status in ['400', '401', '403', '404', '409', '503']:
                    self.assertIn(status, responses)
                schema = responses['200']['content']['application/json']['schema']
                for alternative in schema.get('anyOf', [schema]):
                    name = alternative['$ref'].split('/')[-1]
                    envelope = envelopes[name]
                    data = envelope['properties']['data']
                    if name not in UNTYPED_ENVELOPES:
                        self.assertIn('$ref', data['items'] if data.get('type') == 'array' else data)
        error = self.document['components']['schemas']['IamErrorEnvelope']
        self.assertEqual([None], error['properties']['data']['enum'])
        self.assertEqual([False], error['properties']['success']['enum'])
        self.assertIn('AuthorizationUnavailable', error['properties']['code']['enum'])

    def test_candidate_purpose_filters_and_export_status_are_explicit(self):
        for operation_id, expected in [
            ('tenantListDepartments', 'MANAGED_DEPARTMENT'),
        ]:
            purpose = next(item for item in self.by_id[operation_id]['query'] if item['name'] == 'purpose')
            self.assertTrue(purpose['required'])
            self.assertEqual([expected], purpose['schema']['enum'])
        department_tree = self.by_id['tenantListDepartments']
        self.assertEqual(['purpose'], [item['name'] for item in department_tree['query']])
        self.assertEqual('RListDepartmentTreeNode', department_tree['response'])
        member_create = self.by_id['tenantCreateMember']
        self.assertEqual('TenantMemberCreateInput', member_create['request'])
        self.assertEqual('RTenantMemberCreated', member_create['response'])
        self.assertIn('phone', self.schemas[member_create['request']]['required'])
        tenant_filters = {item['name']: item for item in self.by_id['tenantListMembers']['query']}
        self.assertEqual(200, tenant_filters['pageSize']['schema']['maximum'])
        self.assertEqual(20, tenant_filters['pageSize']['schema']['default'])
        self.assertIn('phone', tenant_filters)
        self.assertIn('email', tenant_filters)
        self.assertEqual('string', tenant_filters['departmentId']['schema']['type'])
        self.assertEqual(['ACTIVE', 'SUSPENDED', 'REMOVED'], tenant_filters['status']['schema']['enum'])
        platform_filters = {item['name'] for item in self.by_id['platformListMembers']['query']}
        self.assertEqual({'page', 'pageSize', 'name', 'status', 'ids'}, platform_filters)
        tenant_list = {item['name']: item for item in self.by_id['platformListTenants']['query']}
        self.assertEqual({'page', 'pageSize', 'name', 'status'}, set(tenant_list))
        self.assertEqual(['ENABLED', 'DISABLED'], tenant_list['status']['schema']['enum'])
        application_list = {item['name']: item for item in self.by_id['platformListApplications']['query']}
        self.assertEqual({'page', 'pageSize', 'name', 'status', 'baseline', 'domain', 'view'}, set(application_list))
        self.assertTrue(application_list['domain']['required'])
        self.assertEqual(['ENABLED', 'DISABLED'], application_list['status']['schema']['enum'])
        self.assertEqual('boolean', application_list['baseline']['schema']['type'])
        self.assertEqual({'type': 'string', 'enum': ['CATALOG', 'SUMMARY'], 'default': 'CATALOG'},
                         application_list['view']['schema'])
        application_response = self.document['paths']['/v1/platform/applications']['get']['responses']['200']
        self.assertEqual(
            ['#/components/schemas/RPageResponseResourceDetailApplicationRecord',
             '#/components/schemas/RPageResponseResourceDetailApplicationSummary'],
            [item['$ref'] for item in application_response['content']['application/json']['schema']['anyOf']])
        export_status = self.by_id['tenantGetMemberExportStatus']
        self.assertEqual('/v1/tenant/members/export/{id}/status', export_status['path'])
        self.assertEqual('RExportTask', export_status['response'])
        self.assertEqual('get', export_status['method'])
        self.assertIn('purpose', self.schemas['AccountLookupInput']['required'])
        self.assertIn('/v1/me/profile', self.document['paths'])
        self.assertIn('/v1/me/password', self.document['paths'])
        self.assertIn('/v1/platform/accounts', self.document['paths'])
        self.assertIn('/v1/platform/dictionaries', self.document['paths'])
        dict_query = {item['name']: item for item in self.by_id['platformListDictionaries']['query']}
        self.assertEqual(['tree', 'page', 'items'], dict_query['view']['schema']['enum'])
        self.assertEqual(['current', 'size'], [item['name'] for item in self.by_id['platformListIdAllocations']['query']])

    def test_management_controllers_match_published_routes_excluding_oss_and_inner(self):
        published = {(normalize_path(route['path']), route['method']) for route in self.route_items}
        # 历史快照保持可重现。FC1 在新项目中由来源共享控制器提供查单。
        retired = {('/v1/assets/uploads', 'post'), ('/v1/tenant/downloads/{}/link', 'post')}
        self.assertTrue(retired.issubset(published))
        published -= retired
        operation = ('/v1/file-operations/{}', 'get')
        published.add(operation)
        # 集中审计的来源权限探测与列表使用同一域，已归档的 IAM 快照保持不变。
        for domain in ('platform', 'tenant'):
            published.add((f'/v1/{domain}/authorization/audits/capability', 'get'))
        controllers = controller_operations()
        sdk = ROOT / 'ingot-framework/ingot-file-client/src/main/java/com/ingot/framework/file/SourceFiles.java'
        controllers.update((normalize_path(path), method.lower()) for method, path in METHOD_MAPPING.findall(sdk.read_text())
                           if path.startswith('/v1/'))
        self.assertFalse(retired & controllers)
        self.assertEqual(set(), published - controllers)
        self.assertEqual(set(), controllers - published)
        self.assertFalse(any(path.startswith('/v1/oss') or path.startswith('/inner/')
                             for path, _ in published))
        self.assertIn(operation, controllers)


if __name__ == '__main__':
    unittest.main()
