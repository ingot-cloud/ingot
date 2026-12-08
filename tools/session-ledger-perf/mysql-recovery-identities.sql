-- Use the candidate Auth database and substitute the verified IAM database name.
SELECT JSON_OBJECT(
    'type', 'identity_recovery',
    'serverUuid', @@GLOBAL.server_uuid,
    'mode', control.mode,
    'blockedScopes', (
        SELECT COUNT(*)
        FROM auth_security_scope AS scope
        WHERE scope.authority_incarnation = control.authority_incarnation AND scope.status = 'BLOCKED'
    ),
    'preparedAuthMutations', (
        SELECT COUNT(*)
        FROM auth_security_operation AS operation
        WHERE operation.authority_incarnation = control.authority_incarnation AND operation.status = 'PREPARED'
    ),
    'pendingIamMutations', (
        SELECT COUNT(*)
        FROM __IAM_DATABASE__.iam_security_mutation AS mutation
        WHERE mutation.status NOT IN ('COMMITTED', 'ROLLED_BACK')
    )
)
FROM auth_security_control AS control
WHERE control.id = 'current';
