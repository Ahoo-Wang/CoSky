---
title: 配置管理
description: 由 CoSky 提供 Spring 属性，实时刷新，并保留 revision。
---

# 配置管理

面向通过 CoSky 加载 Spring Boot 属性的应用开发者，以及管理 Config 的运维人员：本页说明 Config 规则、`spring.config.import`、实时刷新、revision、回滚和 zip 导入导出。

**Config** 是 namespace 中一份有名称的文档，包含名称、格式和内容，内容最大 1 MiB。

| 字段 | 规则 |
|---|---|
| 名称 | 字母、数字、`.`、`_`、`-` 和 `/`，最长 253 个字符，不能以 `/` 开头或结尾，不能包含 `//`，也不能有 `.` 或 `..` 路径段。`shared/datasource.yaml` 是一个名称。 |
| 格式 | `YAML`、`JSON`、`PROPERTIES` 或 `TEXT`，随 Config 声明。只有导入 zip 文件时才为新建的 Config 按扩展名推断（`.yaml`/`.yml`、`.json`、`.properties`，其余为 `TEXT`）；覆盖已有 Config 时保留它原有的格式和标签。 |
| 内容 | UTF-8。server 保存它的 SHA-256，你可以用来比较，但不能设置。 |

## 加载到 Spring

```yaml
spring:
  config:
    import: "optional:cosky:order-service.yaml,cosky:shared/datasource.yaml"
cosky:
  endpoints: cosky.internal:9090
  token: ${COSKY_TOKEN}
  namespace: prod
```

- 一开始只有 `default`。使用其他 namespace 之前要先创建：`curl -X PUT localhost:8080/v1/namespaces/prod -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' -d '{"namespace":{}}'`。
- `cosky:` 不带 `optional:` 时，Config 加载失败会让应用启动失败，包括连不上任何 server 且没有快照的情况。server 拒绝时会立即失败，日志中会说明原因。
- YAML 和 JSON 按 YAML 解析，properties 按 properties 解析。TEXT 类型的 Config 成为一个以 Config 名命名的属性。
- [`cosky.config.load-timeout`](./properties.md#spring-boot-starter)（5 秒）限制一次导入等待 server 的时间。全部 starter 配置项见[配置属性](./properties.md#spring-boot-starter)。
- 导入时使用读取到该文档为止已知的 `cosky.*` 连接，所以这些设置要放在同一个文档或环境变量中。见[按 profile 设置](#按-profile-设置)。

### 按 profile 设置

Spring 在确定生效的 profile 之前就加载文档中的导入。各个 profile 使用不同的 namespace 或 server 时，让每个 profile 各有自己的导入：

```yaml
spring:
  config:
    activate.on-profile: dev
    import: "cosky:order-service.yaml"
cosky:
  endpoints: cosky.dev:9090
  namespace: dev
---
spring:
  config:
    activate.on-profile: prod
    import: "cosky:order-service.yaml"
cosky:
  endpoints: cosky.internal:9090
  namespace: prod
```

也可以通过环境变量 `COSKY_ENDPOINTS` 和 `COSKY_NAMESPACE` 设置，所有 profile 共用一个导入。

- **导入在公共文档中，`cosky.namespace` 或 `cosky.endpoints` 在某个 profile 的文档中：** 还不知道该 profile 的设置时，Config 已经从公共的位置加载。应用会拒绝启动并说明原因，而不是带着另一个环境的配置运行。8.0.1 及之前的版本会带着它启动。
- **导入在 `application.yaml` 中，设置在 `application-prod.yaml` 中：** Spring 之后才读取后者，所以这些设置对导入不起作用，对导入建立的连接也不起作用，而服务发现和注册用的是同一个连接。应用启动时会记录一条警告。

## 实时刷新

classpath 中有 `spring-cloud-context` 时，被导入的 Config 发生变化会发布 Spring Cloud 的 `RefreshEvent`，`@RefreshScope` 中的 bean 和 `@ConfigurationProperties` bean 都能看到新值。启动时还不存在的 Config 也一样。用 `cosky.config.refresh.enabled: false` 可以关闭。

应用以加载时看到的内容为基准比较，所以加载之后、开始监听之前的变化也不会漏掉。

`optional:` 的 Config 被删除时，它的值会在这次刷新中从应用里消失。必选的 Config 会保留最后的值并记录警告，因为没有可以回退的值，等 Config 恢复后再继续跟随。应用从与 server 不一致的[快照](./sdk.md#快照)启动时也是如此：先使用快照中的内容，连接后再跟随 server。

只由另一个 Config 的 `spring.config.import` 引入的 Config，在那条导入被去掉后第一次成功的刷新中从应用里消失，应用也不再监听它，除非还有别的导入引用它。应用自己调用 `ContextRefresher.refresh()` 的刷新也是如此。

## 写入

使用 [Dashboard](./dashboard.md) 或 [REST API](./rest-api.md)。一次写入替换整个 Config：

```bash
curl -X PUT localhost:8080/v1/namespaces/prod/configs/shared%2Fdatasource.yaml \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'If-Match: "42"' \
  -d '{"config":{"format":"CONFIG_FORMAT_YAML","content":"url: jdbc:mysql://db/orders"}}'
```

| 请求头 | 含义 |
|---|---|
| `If-Match: "42"` | 仅当它仍在 revision 42。否则返回 `409`，不做任何改动。 |
| `If-None-Match: *` | 仅当它不存在。 |
| 都不带 | 直接写入。 |

Dashboard 总是发送前两者之一，所以不会覆盖别人的修改。写入相同的内容不会有任何变化：没有新 revision，也没有事件，返回的是 Config 已有的 revision。

名称中的 `/` 在路径里要编码成 `%2F`，因为名称是一个路径段。

## 历史与回滚

每个 Config 保留最近 20 个 revision，新的在前：

```bash
curl localhost:8080/v1/namespaces/prod/configs/app.yaml/history \
  -H "Authorization: Bearer $COSKY_TOKEN"
```

回滚是把较早 revision 的内容写成一个新 revision，所以历史只增不减：

```bash
curl -X POST localhost:8080/v1/namespaces/prod/configs/app.yaml:rollback \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  -H 'Content-Type: application/json' -d '{"toRevision":"41"}'
```

删除 Config 后，它的历史会保留到重新创建或 namespace 被删除，回滚可以把它恢复回来。

## 导入与导出

zip 文件可以一次移动多个 Config。每个条目的路径就是 Config 名称，扩展名决定新建 Config 的格式。

```bash
curl -o configs.zip localhost:8080/v1/namespaces/prod/configs:export \
  -H "Authorization: Bearer $COSKY_TOKEN"
```

```bash
curl -X POST localhost:8080/v1/namespaces/staging/configs:import \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  --data-binary @configs.zip
```

导入会覆盖同名 Config（保留其原有格式和标签），一次最多 10,000 个条目，压缩包大小不超过[固定限制](./properties.md#固定限制)（64 MiB）。压缩包中的目录会被跳过，并且必须为空。

## 保管机密

Config 内容没有加密，无论是在 server 上，还是在客户端落盘的[快照](./sdk.md#快照)里。用 `cosky.snapshot.include-config: false` 可以让快照不包含 Config。真正的机密请放在专门的系统中。
