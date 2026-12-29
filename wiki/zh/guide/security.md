---
title: 安全
description: 用 token 或 OIDC 登录，用角色说明谁能做什么，加密连接，并查看审计日志。
---

# 安全

本页面向在 CoSky server 上配置认证、角色、TLS 和审计日志的运维人员。每次调用都经过 server 并在那里检查，包括应用的调用。除了 server，没有任何东西接触 Redis，所以请像保护数据本身一样保护 Redis 和它的凭据。

## 谁在调用

| 主体 | 登录方式 | 用于 |
|---|---|---|
| `SERVICE_ACCOUNT` | token，`cosky_<id>_<secret>` | 程序，以及没有 OIDC 时的人员 |
| `USER` 和 `GROUP` | OIDC ID Token | 人员 |

token 放在 `Authorization: Bearer` 中，gRPC 和 HTTP 相同。server 只保存它的 SHA-256，明文只在创建时显示一次。

一个账号最多持有两个有效 token，这样轮换时不会中断：创建第二个，把程序迁过去，再吊销第一个。创建新 token 时会自动清理已过期的 token，它们不会妨碍轮换。吊销立即生效，已打开的流也不例外。

### 第一个 token

首次启动时，如果没有任何角色绑定，server 会把 `COSKY_BOOTSTRAP_TOKEN` 变成 `admin` ServiceAccount，并在所有 namespace 上授予 `admin` 角色。用它创建真正的账号，然后吊销它。

```bash
export COSKY_BOOTSTRAP_TOKEN="cosky_$(openssl rand -hex 8)_$(openssl rand -hex 16)"
```

- **足够强。** secret（第二个 `_` 之后的部分）至少要有 22 个字母和数字，约 128 位；上面的命令生成 32 个十六进制字符。开启鉴权时，server 每次启动都检查它，不管用不用得到；更短或格式不对就拒绝启动，并且不会打印它。
- **只在不存在用户创建的角色绑定时读取：** 首次启动时，以及 Redis 丢失全部数据之后，见[备份与恢复](./backup.md#redis-丢失全部数据时)。server 为 namespace 自动创建的绑定不计入其中。其他时候换一个值不起作用。
- **吊销之后，** 把环境变量或 Secret 换成一个没人用过的新 token，作为应急凭据保管，或者删除它。保持原样的话，Redis 丢失数据后，已吊销的 token 会重新成为管理员。删除的话，发生这种丢失后谁也无法登录，直到你设置一个并重启。
- 没有设置时，没有角色绑定的 server 会正常启动并记录一条警告，但谁也无法登录。

### 丢失管理员 token

一旦有了角色绑定，server 就不再读取 bootstrap token，换一个新的也没用。所以请事先留好第二条路：绑定 `admin` 的 OIDC 组，或者离线保存的另一个管理员账号 token。用它通过 `POST /v1/serviceaccounts/admin/tokens` 创建新 token，再用 `DELETE /v1/serviceaccounts/admin/tokens/<id>` 吊销丢失的那个。

如果已经没有任何管理员，最后的办法是运行一个关闭鉴权的 server，在它上面每个调用者都是管理员：

1. 在同一个 Redis 上多运行一个 `--cosky.auth.enabled=false` 的 server，并确保别人访问不到它：不放在 Service 或负载均衡后面，端口只绑定到 `localhost`。其他副本保持原样。
2. 它会记录一条错误日志，说明鉴权已关闭。用 `POST /v1/serviceaccounts/admin/tokens` 创建 token，吊销丢失的那个。
3. 立即停掉它。

### OIDC

```yaml
cosky:
  auth:
    oidc:
      issuer: https://idp.example.com/realms/main
      client-id: cosky-dashboard
```

server 用提供方的密钥检查签名、签发者、受众和有效期。`sub` 成为 `USER` 名称，`groups` 声明（见 `groups-claim`）成为 `GROUP` 名称。token 的受众必须是 `audience`，没有设置时是 client。

Dashboard 通过带 PKCE 的授权码流程登录，所以要把 `cosky-dashboard` 注册为公开客户端，并把 Dashboard 的地址设为重定向 URI 和退出登录后的返回地址。提供方必须允许这个来源调用它的 token 端点，浏览器和 server 也必须能通过同一个地址访问签发者。同时设置了 `issuer` 和 `client-id` 时，`GET /v1/auth/config` 会在登录前把这些公开值（`issuer`、`clientId`、`scopes`）提供给页面，不包含其他内容。

`scopes` 默认是 `openid` 和 `profile`。只有提供方确实有某个 scope 时才添加，因为它会拒绝不认识的 scope。有些提供方要求某个 scope 才返回分组，有些要求 `offline_access` 才发放 refresh token。

- **保持登录。** Dashboard 在 ID token 到期前用 refresh token 续期。如果提供方不发放 refresh token，token 到期后就要重新登录，默认配置的 Keycloak 上是 5 分钟。refresh token 和 ID token 一样保存在标签页中，随标签页结束。实时视图在打开它的 ID token 到期时结束，Dashboard 用续期后的 token 重新打开：在提供方被移出某个组的人，最迟一个 token 的有效期后就看不到该组能看的内容。
- **退出登录**时，如果提供方提供 `end_session_endpoint`，也会结束提供方的会话，下次登录会要求输入密码。
- **提供方不可用时**，server 仍能启动，应用继续使用自己的 token 工作。已登录的用户在 ID token 到期前不受影响，新的登录会失败：server 返回 `UNAVAILABLE`（`IDENTITY_PROVIDER_UNAVAILABLE`），而不是认为 token 无效。请保留一个 ServiceAccount token，以便在此期间登录。

### Keycloak

以下配置在 Keycloak 26 上实测过。其他提供方遵循同样的标准，但都没有实测过。

1. 创建客户端 `cosky-dashboard`，关闭 client authentication，开启 standard flow。把 valid redirect URIs 设为 `https://cosky.example.com/*`，web origins 设为 `https://cosky.example.com`。
2. 在客户端专属的 scope 中添加 **Group Membership** mapper：token claim name 设为 `groups`，关闭 **Full group path**，开启 **Add to ID token**。如果开启 full path，分组名称会是 `/devs`。
3. 把角色绑定到分组。用户的 `sub` 是一串不透明的 id，所以绑定分组更方便。还没有角色的用户会在 Dashboard 中看到自己的 `sub` 和所属的分组，可以转告管理员。

```bash
curl -X PUT localhost:8080/v1/rolebindings/devs-view \
  -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' \
  -d '{"roleBinding":{"role":"viewer","subjects":[{"type":"TYPE_GROUP","name":"devs"}],"namespaces":["*"]}}'
```

## 谁能做什么

**Role** 持有规则，**RoleBinding** 在某些 namespace 中把角色授予主体。有四个内置角色，Role 不能使用它们的名称：

| 角色 | 允许 |
|---|---|
| `admin` | 一切 |
| `viewer` | 读取和 watch 一切 |
| `client` | 读取和 watch Config，读取、watch 和写入 Instance |
| `service` | 同 `client`，但只能写服务名与主体同名的 Instance |

### 给应用的 token

每个 namespace 都自带一个同名的 ServiceAccount，在这个 namespace 中绑定了 `client`。同一个 namespace 的应用共用它的 token 就能接入，不需要别的准备。token 只需创建一次：在 Dashboard 的 **Namespace** 页面点 **Connect** → **Create token**（或在 **Security → Service Account** 下对与 namespace 同名的账号点 **New token**）；或者在 `COSKY_TOKEN` 中放管理员的 token，然后：

```bash
curl -X POST localhost:8080/v1/serviceaccounts/prod/tokens \
  -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' -d '{}'
```

返回的就是 token，只显示一次。把它作为 `cosky.token`（`COSKY_TOKEN`）交给应用。没有 token，或者 token 的角色不允许时，应用会在启动时停下并说明原因。

- **只对这个 namespace 的这一代有效。** namespace 删除后再创建就是新的一代，账号也是新的，没有 token：旧 token 什么也访问不了。
- **你自己建的不会被改动。** 已有同名的 ServiceAccount 或 RoleBinding 是你自己建的时，server 不动它们，这个 namespace 就没有自带的账号。server 用标签 `cosky.namespace` 和 `cosky.generation` 标记自己创建的，对 ServiceAccount 或 RoleBinding 的写入既不能设置也不能去掉它们。
- **关闭：** `cosky.auth.namespace-accounts: false`。已经建好的账号会保留，直到你删除它们。

要区分各个应用、单独吊销某一个，或者在审计日志里看出是谁做的，就给应用建一个与服务同名的 ServiceAccount，绑定 `service`：它只能注册这个服务，读取的范围和 `client` 一样。

```bash
curl -X PUT localhost:8080/v1/serviceaccounts/order \
  -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' \
  -d '{"serviceAccount":{"description":"The order service"}}'
curl -X PUT localhost:8080/v1/rolebindings/order-service \
  -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' \
  -d '{"roleBinding":{"role":"service","subjects":[{"type":"TYPE_SERVICE_ACCOUNT","name":"order"}],"namespaces":["prod"]}}'
curl -X POST localhost:8080/v1/serviceaccounts/order/tokens \
  -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' -d '{}'
```

范围还要更小，比如只读自己的 Config，就自定义角色。

自定义角色如下：

```json
{
  "role": {
    "description": "运行订单服务",
    "rules": [
      {"kinds": ["KIND_INSTANCE"], "namespaces": ["*"], "verbs": ["VERB_PUT", "VERB_DELETE"], "names": ["order"]},
      {"kinds": ["KIND_INSTANCE"], "namespaces": ["*"], "verbs": ["VERB_GET", "VERB_WATCH"]},
      {"kinds": ["KIND_CONFIG"], "namespaces": ["*"], "verbs": ["VERB_GET", "VERB_WATCH"], "names": ["order-service.yaml", "shared/*"]}
    ]
  }
}
```

```json
{
  "roleBinding": {
    "role": "order-service",
    "subjects": [{"type": "TYPE_SERVICE_ACCOUNT", "name": "order"}],
    "namespaces": ["prod"]
  }
}
```

- 任一绑定角色的任一规则匹配，调用就被允许。规则只在它自己的 namespace 与绑定的 namespace 重叠的范围内生效。
- `names` 留空匹配所有对象；否则是精确值，或以 `*` 结尾的前缀，匹配 Config 名称、Instance 的**服务名**或对象名。
- 全局类型（Namespace、ServiceAccount、Role、RoleBinding）位于 namespace `_system`。
- 谁都不能授予超出自己所持有的权限。写 Role 要求在规则列出的每个 namespace 中持有它的每条规则，`*` 只有在 `*` 上持有才算。写 RoleBinding 要求在绑定的 namespace 中持有它的角色所授予的权限：`service` 是每个主体自己服务的 Instance，主体是组时是任意服务的 Instance；还不存在的角色，要求持有那里的全部权限。为 ServiceAccount 创建 token 要求持有这个账号能做的一切；对 namespace 自带的账号，就是该 namespace 中的 `client`，不论它的绑定此刻是什么，因为 server 会恢复这个绑定。否则 server 返回 `PERMISSION_DENIED`，并说明你缺少哪一项。管理员持有全部权限，所以不受影响。
- 能写 Role、RoleBinding 和 ServiceAccount 的人，仍然可以收回别人的权限，并把自己持有的权限授予任何人：只授予负责管理权限的人。
- `GET` 包括列表，列表中只出现规则允许的对象。
- 租约属于创建它的主体，所以一个账号不能把实例挂到别人的租约上。
- 角色的变化会影响已打开的 Watch 流：失去权限的流会被取消，允许的对象名称范围发生变化的流会重新开始并获取新的快照。
- 通过 REST 写入时，调用方没有权限的请求会在读取请求体之前被拒绝，并照常记录一条审计日志。

`GET /v1/me` 显示 server 认为你是谁，以及你的有效规则。

`cosky.auth.enabled: false` 时任何人都可以做任何事，只用于开发：使用 Redis 时，server 每次启动都会记录一条错误日志，并报告 `cosky_auth_enabled 0`（见[部署](./deployment.md#可观测性)）。

## TLS

没有 TLS 时，token 明文经过网络，所以生产环境请开启。server 使用 Spring 的 SSL bundle：

```yaml
spring:
  ssl:
    bundle:
      jks:
        cosky:
          keystore:
            location: file:/etc/cosky/server.p12
            password: ${KEYSTORE_PASSWORD}
            type: PKCS12
  grpc:
    server:
      ssl:
        bundle: cosky
server:
  ssl:
    bundle: cosky
```

客户端：

```yaml
cosky:
  tls:
    enabled: true
    trusted-certificates: /etc/cosky/ca.pem   # 用于私有 CA；否则由 JVM 的信任库决定
```

目前还不支持双向 TLS：客户端用 token 证明身份。

开启 TLS 后，8080 端口只接受 HTTPS，[Actuator 的单独端口](./deployment.md#actuator-使用单独端口)沿用同样的设置，也只接受 HTTPS，而镜像的健康检查和 `k8s/base` 中的探针使用 HTTP。让 Actuator 的端口保持明文：

```yaml
management:
  server:
    port: 8081
    ssl:
      enabled: false
```

`k8s/base` 的探针已经访问 8081 端口：在它的环境变量中加上 `MANAGEMENT_SERVER_SSL_ENABLED=false`。镜像的健康检查跟随 `MANAGEMENT_SERVER_PORT`，所以请这样设置端口，或者给容器单独配置健康检查：`docker run --health-cmd 'curl -f http://localhost:8081/actuator/health/liveness || exit 1'`。

## 审计

每次写入（包括因缺少权限被拒绝的写入，REST 上在读取请求体之前即拒绝）和每次登录失败都是 `cosky.audit` logger 中的一行 JSON，包含 `time`、`subject`、`verb`、`kind`、`namespace`、`name`、`revision`、`result` 和 `remote` 字段（不适用的字段省略）。Config 内容和 token 不会出现。server 自己不保存审计数据：请用日志系统收集这些行，保留多久也由它决定。

## 没有保护的内容

- Config 内容没有加密，无论是在 Redis 还是在客户端[快照](./sdk.md#快照)里。
- 能访问 Redis 的人可以读取和修改一切，绕过以上所有措施。给 server 一个专用的 Redis 用户，网络与他人共用时再加上 TLS：见[部署](./deployment.md#凭据与-tls)。
- 实例元数据对任何有权读取该实例的人可见。
- `GET /v1/auth/config` 不需要 token：它只在同时设置了 `issuer` 和 `client-id` 时返回公开的 OIDC 客户端配置（`issuer`、`clientId`、`scopes`），否则返回空对象。
- REST API 的文档 `/v3/api-docs` 和 Swagger UI `/swagger-ui.html` 不需要 token，从中发出的调用需要。`springdoc.api-docs.enabled=false` 同时关闭两者；`springdoc.swagger-ui.enabled=false` 只关闭 Swagger UI。
- `/actuator/health`、`/actuator/info` 和 `/actuator/prometheus` 不需要 token，指标中包含 namespace 名称。没有移走时它们在 8080 端口上：请像 `k8s/base` 那样给它们一个[单独的端口](./deployment.md#actuator-使用单独端口)，只让探针和 Prometheus 访问。
- 9090 端口上的 gRPC 健康检查不需要 token。gRPC 反射默认关闭，可用 `spring.grpc.server.reflection.enabled` 打开。
