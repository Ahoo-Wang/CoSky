---
title: 快速开始
description: 运行一个 CoSky server，把 Config 提供给 Spring Boot 应用，并从另一个应用找到它。
---

# 快速开始

::: tip 从 6.x 来？
8.0 是一个新系统，6.x 上的应用看不到它：切换方法见[从 6.x 迁移](./upgrade-8.md)。`ahoowang/cosky:latest` 指向 8.0，所以 6.x 的部署请写明版本，比如 `6.2.0`。6.x 的文档在 [`v6` 分支](https://github.com/Ahoo-Wang/CoSky/tree/v6/wiki/zh/guide)中。
:::

面向首次体验 CoSky 的开发者：本指南带你启动一个本地开发模式的 server，向 Spring Boot 4 应用下发可实时刷新的 Config，并从另一个应用按服务名调用它。支持的版本见[环境要求](./requirements.md)。

## 1. 启动 server

```bash
docker run -p 8080:8080 -p 9090:9090 ahoowang/cosky:8.0.2 --dev
```

`--dev` 不需要 Redis，也不需要登录。重启后什么都不会保留，所以不要用于生产环境，正式部署见[部署](./deployment.md)。9090 端口通过 gRPC 服务应用；8080 端口提供 REST API 和 Dashboard，地址是 <http://localhost:8080>。

## 2. 添加 starter

```kotlin
dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
    implementation(platform("org.springframework.cloud:spring-cloud-dependencies:2026.0.0"))
    implementation(platform("me.ahoo.cosky:cosky-bom:8.0.2"))
    implementation("me.ahoo.cosky:cosky-spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.cloud:spring-cloud-context") // 用于实时刷新
}
```

使用 Kotlin 时还要加上 Gradle 插件 `kotlin("plugin.spring")`：下文 `@RefreshScope` 中的 bean 必须是 open 的。

## 3. 配置应用

```yaml
# application.yaml
server:
  port: 8081 # 8080 是 CoSky server 占用的
spring:
  application:
    name: provider
  config:
    import: "optional:cosky:provider.yaml"
cosky:
  endpoints: localhost:9090
  namespace: default
```

Web 服务器就绪后，应用会注册为服务 `provider`，并导入 Config `provider.yaml`。有了 `optional:`，这个 Config 还不存在时应用也能启动。

## 4. 创建 Config

```bash
curl -X PUT localhost:8080/v1/namespaces/default/configs/provider.yaml \
  -H 'Content-Type: application/json' \
  -d '{"config":{"format":"CONFIG_FORMAT_YAML","content":"example:\n  greeting: Bonjour"}}'
```

`@RefreshScope` 中的 bean 不用重启就能看到新值：

```kotlin
@RestController
@RefreshScope
class HelloController(@Value("\${example.greeting:Hello}") private val greeting: String) {
    @GetMapping("/hello/{name}", produces = [MediaType.TEXT_PLAIN_VALUE])
    fun hello(@PathVariable name: String): String = "$greeting, $name"
}
```

```bash
curl localhost:8081/hello/World
```

它返回 `Bonjour, World`。换一个问候语再写一次这个 Config，下一次调用就返回新的问候语。

## 5. 从另一个应用找到它

第二个应用按服务名调用 provider。它使用相同的依赖，再加上 `spring-cloud-starter-loadbalancer`（以及下面 `suspend` 处理器所需的 `kotlinx-coroutines-reactor`）：

```kotlin
implementation("org.springframework.cloud:spring-cloud-starter-loadbalancer")
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
```

```yaml
# application.yaml
server:
  port: 8082
spring:
  application:
    name: consumer
cosky:
  endpoints: localhost:9090
  namespace: default
```

`@LoadBalanced` 让 `WebClient` 把 URL 的主机名当作服务名，从 CoSky 已知的实例中选一个：

```kotlin
@SpringBootApplication
class ConsumerApplication {
    @Bean
    @LoadBalanced
    fun webClientBuilder(): WebClient.Builder = WebClient.builder()
}

@RestController
class CallController(builder: WebClient.Builder) {
    private val provider = builder.baseUrl("http://provider").build()

    @GetMapping("/call/{name}", produces = [MediaType.TEXT_PLAIN_VALUE])
    suspend fun call(@PathVariable name: String): String =
        provider.get().uri("/hello/{name}", name).retrieve().awaitBody()
}
```

```bash
curl localhost:8082/call/World
```

它返回来自 provider 的 `Bonjour, World`。

在 Apple 芯片的 Mac 上，Netty 可能记录一条错误：无法加载 `MacOSDnsServerAddressStreamProvider`，因为 Reactor Netty 只带了 Intel 版的这个库。加上另一个就不会再报：

```kotlin
runtimeOnly("io.netty:netty-resolver-dns-native-macos::osx-aarch_64")
```

## 6. 看一看

打开 <http://localhost:8080> 的 [Dashboard](./dashboard.md)。实例显示在 **Service** 下，旁边标着 **Leased**；首页的拓扑图显示谁在调用谁。服务端每 30 秒记录一次拓扑（[`cosky.view.topology-flush-interval`](./properties.md#watch-与读取)），所以 consumer 启动后最多半分钟才出现在那里和下面的结果中：

```bash
curl localhost:8080/v1/namespaces/default/views/topology
```

## 运行示例

仓库中有这个完整的示例，[`examples/README.md`](https://github.com/Ahoo-Wang/CoSky/blob/main/examples/README.md) 有详细步骤：

```bash
./gradlew :server:run --args='--dev'
```

```bash
./gradlew :examples:provider:run
```

```bash
./gradlew :examples:consumer:run
```

## 下一步

- [配置管理](./configuration.md)：格式、revision、回滚和导入。
- [服务发现](./service-discovery.md)：租约、权重和固定实例。
- [部署](./deployment.md)和[安全](./security.md)：接入真实流量之前必读。
