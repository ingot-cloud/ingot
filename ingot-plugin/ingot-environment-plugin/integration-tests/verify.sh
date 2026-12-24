#!/usr/bin/env bash
# 在已有 Gradle 依赖缓存的检出中执行。只选择不依赖实际 Nacos 或业务数据库的测试。
set -euo pipefail
tests=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
plugin=$(dirname "$tests")
cd "$plugin/../.."
for script in services-env/setup.sh deploy/services/*.sh; do bash -n "$script"; done
./gradlew --offline --console=plain -p "$plugin" validatePlugins :cli:test :cli:installDist
java "$tests/SetupSmoke.java"
./gradlew --offline --no-daemon --console=plain --max-workers=4 \
    :ingot-framework:ingot-commons:test --tests '*LedgerStorageModeTest' --rerun \
    :ingot-framework:ingot-feign:test --tests '*FeignTimeContractTest' --tests '*ReactiveOAuth2FeignRequestInterceptorTest' --tests '*FeignCredentialLoggingTest' --tests '*OAuth2FeignRequestInterceptorTest' --tests '*NacosFeignConfigurationTest' --tests '*FeignReactiveHttpMessageConvertersTest' --rerun \
    :ingot-framework:ingot-sentinel:test --tests '*SentinelConfigurationSwitchTest' --tests '*SentinelFeignBuilderTest' --rerun \
    :ingot-framework:ingot-security:ingot-security-crypto:test --tests '*H2*Test' --tests '*KeySet*Test' --tests '*InCryptoConfigurationTest' --rerun \
    :ingot-framework:ingot-security:ingot-security-common:test --tests '*RemoteSessionAuthorityHttpTest' --tests '*SecurityLedgerStorageConfigurationTest' --rerun \
    :ingot-service:ingot-auth:ingot-auth-provider:test --tests '*AuthorityServiceVerifierTest' --tests '*LedgerStorageWiringTest' --tests '*LedgerStorageGuardTest' --tests '*LedgerAdministrationStorageModeTest' --rerun \
    :ingot-service:ingot-iam:ingot-iam-provider:test --tests '*NacosMybatisBindingTest' --tests '*IamStorageWiringTest' --tests '*IamMutationStorageGuardTest' --rerun \
    :ingot-service:ingot-auth:ingot-auth-provider:bootJar \
    :ingot-service:ingot-iam:ingot-iam-provider:bootJar \
    :ingot-service:ingot-member:ingot-member-provider:bootJar \
    :ingot-service:ingot-file:ingot-file-provider:bootJar \
    :ingot-service:ingot-security:ingot-security-provider:bootJar \
    :ingot-service:ingot-audit:bootJar \
    :ingot-service:ingot-bff:bootJar \
    :ingot-service:ingot-gateway:bootJar

# Python 用例读取本次制品中的资源和 Spring 库。设置 IDEA_HOME 后还会加载本机 IDE 的配置解析器。
unset IAM_DATABASE INGOT_SERVICE_ENV_DIR
python3 -B -m unittest discover -s deploy/services
python3 -B tools/iam/test_service_naming.py
python3 -B services-env/test_lifecycle.py
python3 -B services-env/test_secrets_ops.py
INGOT_TEST_BOOT_JARS=1 python3 -B services-env/test_setup.py -v
git diff --check
git diff --cached --check
