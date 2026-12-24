# Ingot

[English](./README.md) | [简体中文](./README.zh-CN.md)

Ingot is an enterprise microservices platform for SaaS and multi-tenant applications. It provides reusable services and framework modules for identity and access management, tenant isolation, security policies, data access, caching, object storage, task scheduling, and other common platform concerns.

The project is designed for teams building business systems on the Spring ecosystem who want a consistent security model and a production-oriented foundation instead of recreating the same infrastructure for every service.

## Highlights

- **Identity and access management** — OAuth 2.0/OIDC authorization, JWT and JWK management, application authorization, roles, permissions, and data scopes.
- **Multi-tenancy** — tenant context propagation and MyBatis-Plus-based data isolation for SaaS workloads.
- **Security foundations** — credential policies, transport encryption, replay protection, account protection, gateway access policies, and security event recording.
- **Reusable infrastructure** — layered caching, dictionaries, event-driven invalidation, object storage, distributed IDs, verification codes, social login, and task scheduling.
- **Cloud-native services** — API gateway, authorization server, BFF, permission management, member management, and security center services.
- **Production operations** — Docker Compose and Docker Swarm deployment assets, environment-specific Nacos configuration, database migrations, performance guidance, and troubleshooting documentation.

## Architecture

| Area | Modules | Purpose |
| --- | --- | --- |
| Cloud services | `ingot-service` | Gateway, authorization, BFF, permission, member, security, and test services |
| Framework | `ingot-framework` | Shared security, data, cache, tenant, OSS, OpenAPI, scheduling, and integration components |
| Gradle plugins | [`ingot-plugin`](./ingot-plugin/README.md) | MyBatis-Plus code generation, service assembly, environment setup and delivery |
| Configuration | `nacos` | Environment-specific service and shared configuration |
| Database | `databases` | Base schemas, seed data, migrations, and rollback scripts |
| Deployment | `deploy` | Middleware and application deployment assets |
| Documentation | `docs` | Product requirements, module guides, operations guides, and engineering standards |
| Specifications | `specs` | Active changes and the accepted behavioral baseline used by the SDD workflow |

### Main services

| Service | Responsibility |
| --- | --- |
| `ingot-gateway` | External API gateway and gateway-level security enforcement |
| `ingot-auth` | OAuth 2.0/OIDC authorization and token services |
| `ingot-bff` | Backend-for-frontend authentication and session flows |
| `ingot-iam-provider` | Permission, role, application, organization, and tenant management |
| `ingot-member-provider` | Member and user-domain capabilities |
| `ingot-security-provider` | Central security policy and security event capabilities |
| `ingot-file-provider` | File references, authorized transfers, storage management and sharing · [File Center deployment and rollback](./deploy/services/FILE-CENTER.md) |
| `ingot-audit` | Optional central audit service for IAM and File · [Audit modes](./services-env/README.md#可选审计服务) |

## Technology stack

| Component | Version or choice |
| --- | --- |
| Java | 21 |
| Gradle | 8.12.1 (Wrapper included) |
| Spring Boot | 3.5.7 |
| Spring Cloud | 2025.0.0 |
| Spring Cloud Alibaba | 2025.0.0.0 |
| Spring Authorization Server | 1.5.3 |
| MyBatis-Plus | 3.5.10.1 |
| Service discovery and configuration | Nacos |
| Persistence and caching | MySQL, Redis, Caffeine |

The authoritative dependency versions are maintained in [`versions.gradle`](./versions.gradle).

## Getting started

Follow the [development and offline release runbook (Chinese)](./docs/guides/deployment/ENV-INSTRUCTIONS.md) for DEV setup, first launch, packaging, artifact handoff, and deployment.

### Prerequisites

- JDK 21
- Git
- Docker with Docker Compose, if you want to run the provided infrastructure or deployment stack

### Clone and build

```bash
git clone https://github.com/ingot-cloud/ingot.git
cd ingot
./gradlew clean build
```

To inspect all available modules and tasks:

```bash
./gradlew projects
./gradlew tasks
```

### Run locally

The seven base services use MySQL, Redis, Nacos, and MinIO. Setting `AUDIT_MODE` to `CENTRAL` adds the audit service and its own MySQL database. Prepare the following resources before startup.

- Middleware definitions: [`deploy/middleware/standalone`](./deploy/middleware/standalone/)
- Database schemas and migrations: [`databases`](./databases/)
- Nacos configuration sets: [`nacos`](./nacos/)

Run the following command at the repository root. Follow the [First-time service setup](./services-env/README.md) guide to join an existing environment or prepare an independent DEV environment. Verify Nacos and database readiness before starting services in IDEA.

```bash
./services-env/setup.sh
```

In IDEA, double-click `ingotSetupDev` under **Gradle → Tasks → ingot**. From a terminal, run the script above on macOS/Linux or `.\services-env\setup.bat` on Windows. Pick one entry point. If prompted, fill in the generated `services-env/env.gradle` and rerun the same command. Setup includes validation. Run `./gradlew ingotCheckDev` for a read-only check. Start individual configurations under Spring Boot in IDEA Services. [Configuration template](./services-env/env.gradle.example)

For a direct Gradle launch, load the common and service-specific variables into the process environment and select the dev profile.

```bash
./gradlew :ingot-service:ingot-gateway:bootRun --args='--spring.profiles.active=dev'
```

For direct deployment with Docker Compose or Swarm, see the [service deployment guide](./deploy/services/README.md). Review all sample credentials, secrets, network settings, and storage paths before using the supplied configuration outside a local environment.

### Package, publish, and deliver

Each environment has one `env.gradle`. DEV keeps it in `services-env/`. TEST and PROD keep theirs under `test/` and `prod/` in the environment root, which defaults to `../ingot-env` next to the repository. The same file holds connection settings, initialization choices and the `release` group that selects target architecture, services and middleware.

Run `ingotSetupTest` to prepare the environment, then `ingotDeliverTest` to produce a package for the server, or `ingotPushTest` to push images to the registry. All of them are under **Gradle → Tasks → ingot** and read that `env.gradle`, so a double-click and `./gradlew <task>` behave the same. Use the `Prod` variants for PROD. The [server delivery walkthrough (Chinese)](./docs/guides/deployment/SERVER-DELIVERY.md) covers the whole path from configuration to installation. Parameters, package layout and CI usage are in the [release guide](./deploy/release/README.md), and the full task list is in the [plugin overview](./ingot-plugin/README.md).

## Documentation

- [First-time service setup](./services-env/README.md)
- [Server delivery walkthrough](./docs/guides/deployment/SERVER-DELIVERY.md) from `env.gradle` to a running server
- [Release and delivery guide](./deploy/release/README.md) covering online and offline packages, customer configuration, target-host deployment, and CI
- [Documentation center](./docs/README.md) — product direction, module documentation, deployment, performance, and troubleshooting
- [Product vision](./docs/requirements/VISION.md) — goals, users, core capabilities, and non-goals
- [Module documentation](./docs/modules/README.md) — implementation and usage guides by module
- [Operations guides](./docs/guides/README.md) — deployment, configuration, performance, upgrades, and troubleshooting
- [Current specifications](./specs/current/README.md) — accepted system behavior
- [Spec-Driven Development workflow](./specs/README.md) — contribution and change-management process

## Development workflow

This repository uses Spec-Driven Development for changes that affect business behavior, data models, public interfaces, or deployment compatibility. Before implementing such a change, read the [SDD workflow](./specs/README.md), inspect the current specifications and active changes, and obtain approval for the relevant change package.

Useful verification commands include:

```bash
./gradlew test
./gradlew clean build
```

## License

Ingot is licensed under the [Apache License 2.0](./LICENSE).
