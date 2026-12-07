# ingot-plugin

Ingot 的 Gradle 插件集中在本目录。根项目从同一次检出加载装配和环境插件。装配与代码生成插件可独立发布到 Maven。

| 插件 | Plugin ID | 接入方式 |
|---|---|---|
| [服务装配](./ingot-assemble-plugin/README.md) | `com.ingot.plugin.assemble` | 仓库内组合构建，也可独立发布至 Maven |
| [MyBatis-Plus 代码生成](./ingot-mybatisplus-plugin/) | `com.ingot.plugin.mybatis` | Maven |
| [开发环境初始化](./ingot-environment-plugin/README.md) | `com.ingot.plugin.environment` | 独立构建，随仓库分发 |

## 📦 插件列表

### 1. ingot-assemble-plugin

简化 Spring Boot 应用的 Docker 镜像构建、推送和保存，支持多环境配置。

**主要功能**：
- 🚀 自动生成 Docker 构建任务
- 🌍 支持多环境配置（开发、测试、生产）
- 📦 支持多平台镜像构建（linux/amd64、linux/arm64）
- 🔐 支持私有镜像仓库认证

**文档**：[ingot-assemble-plugin/README.md](./ingot-assemble-plugin/README.md)

**快速开始**：

```groovy
apply plugin: 'com.ingot.plugin.assemble'

ingotAssemble {
    docker {
        registry "docker-registry.ingotcloud.top"
        username JY_DOCKER_REGISTRY_USERNAME
        password JY_DOCKER_REGISTRY_PASSWORD
        
        tags = [
            "dev": [
                name: "ingot/app-dev",
                dockerfileDir: "src/main/docker/dev"
            ],
            "prod": [
                name: "ingot/app",
                dockerfileDir: "src/main/docker/prod"
            ]
        ]
    }
}
```

### 2. ingot-mybatisplus-plugin

MyBatis Plus 代码生成器插件。

**主要功能**：
- 🔨 根据数据库表生成实体类、Mapper、Service 等代码
- ⚙️ 支持自定义模板和配置

**使用方式**：

```groovy
apply plugin: 'com.ingot.plugin.mybatis'

ingotMybatis {
    // 配置数据库连接等信息
}
```

### 3. ingot-environment-plugin

在 IDEA 同步根项目后，从 **Tasks → ingot** 选择对应环境的 `ingotSetupDev/Test/Prod` 或 `ingotCheckDev/Test/Prod`。TEST、PROD 各用独立的仓库外目录。详见[首次使用手册](../services-env/README.md)。

## 🚀 装配和代码生成插件的安装与使用

### 本地安装

如需本地发布这两个插件，在仓库根目录执行以下命令。

```bash
./gradlew :ingot-assemble-plugin:publishToMavenLocal \
          :ingot-plugin:ingot-mybatisplus-plugin:publishToMavenLocal
```

### 在项目中使用

在模块的 `build.gradle` 中应用插件：

```groovy
apply plugin: 'com.ingot.plugin.assemble'
```

## 📚 文档

- [ingot-assemble-plugin 完整文档](./ingot-assemble-plugin/README.md)
- [配置示例](./ingot-assemble-plugin/examples/)
- [Docker 多环境构建指南](../docs/guides/deployment/DOCKER-MULTI-ENVIRONMENT.md)

## 🔧 开发

### 项目结构

```
ingot-plugin/
├── ingot-assemble-plugin/          # Docker 构建插件
│   ├── examples/
│   └── src/
├── ingot-mybatisplus-plugin/       # MyBatis Plus 插件
│   └── src/
├── ingot-environment-plugin/       # 独立 Gradle 构建
│   ├── settings.gradle
│   ├── src/                        # 插件入口
│   ├── cli/                        # 脚本和 Gradle 共用的环境工具
│   └── integration-tests/          # 按需运行的跨模块验证
└── README.md                        # 本文件
```

### 构建插件

```bash
# 从仓库根目录构建装配和代码生成插件
./gradlew :ingot-assemble-plugin:build :ingot-plugin:ingot-mybatisplus-plugin:build

# 独立构建和验证开发环境插件及 CLI
./gradlew -p ingot-plugin/ingot-environment-plugin build :cli:test
```

### 测试插件

在 `ingot-service` 中的任意模块应用插件进行测试：

```bash
# 测试 Docker 构建
./gradlew :ingot-service:ingot-gateway:dockerBuildDev

# 查看生成的任务
./gradlew :ingot-service:ingot-gateway:tasks --group=ingot
```

## 🤝 贡献

欢迎提交 Issue 和 Pull Request！

## 📄 License

[LICENSE](../LICENSE)
