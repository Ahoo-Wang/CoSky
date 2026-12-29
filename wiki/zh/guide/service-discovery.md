---
title: 服务发现
description: 把实例挂在租约上注册，通过 Spring Cloud 查找，并了解出故障时会发生什么。
---

# 服务发现

面向注册服务实例和调用其他服务的 Spring Boot 及应用开发者：本页说明实例如何挂在租约上注册、服务发现与负载均衡如何工作，以及出故障时会发生什么。

**Instance** 是服务的一个运行副本，包含服务名、端点、权重和元数据。服务就是共用一个名称的一组 Instance。

## 注册

使用 starter 时，应用在 Web 服务器就绪后注册，关闭时自行移除。它最先离开：应用上下文一开始关闭就移除实例，早于 Web 服务器停止接收请求。消费者不再发来新请求，而优雅停机（`server.shutdown: graceful`，Spring Boot 的默认值）处理完在途的请求。之后客户端关闭并撤销租约。

```yaml
spring:
  application:
    name: order-service
cosky:
  registry:
    enabled: true
    weight: 1
    metadata:
      zone: az1
```

- 服务名就是 `spring.application.name`，必须是 DNS 风格的名称：小写字母、数字、`-` 和 `.`，以小写字母或数字开头和结尾，最长 63 个字符。`OrderService` 会被拒绝。
- Spring Cloud 的 `InstancePreRegisteredEvent` 的监听器可以向注册的 metadata 中添加条目，与 Spring Cloud 的其他注册中心一样；添加的条目会被注册，丢失租约后重新注册时也在，而 `cosky.registry.metadata` 保持配置的值不变。
- 单独的管理端口不会注册。
- `spring.cloud.service-registry.auto-registration.enabled: false` 可以关闭注册。全部注册与发现配置项见[配置属性](./properties.md#spring-boot-starter)。

## 租约

一个进程在一个 namespace 中只持有一个租约，无论它注册多少实例，并在每过 TTL（默认 30 秒）的三分之一时续约一次。续约停止后，它的实例就会消失。

| 事件 | 结果 |
|---|---|
| 正常关闭 | 3 秒内撤销租约，实例立即消失。 |
| 崩溃 | 租约到期，再过 TTL 的三分之一后实例消失，默认共 40 秒。 |
| 租约丢失，比如 Redis 故障切换之后 | 客户端发现后最多等待 5 秒，避免所有客户端同时回来，然后重新注册全部实例。 |
| 客户端重连 | 立即续约，不等下一个周期。 |

允许的 TTL 是 5 到 300 秒。

## 查找服务

`DiscoveryClient` 和 `ReactiveDiscoveryClient` 读取本地视图。首次读取一个服务时最多等待 `cosky.discovery.load-timeout`（5 秒），避免把"还不知道"当成"没有实例"。如果 server 拒绝（没有权限或 namespace 不存在），读取会立即抛出 `CoSkyException`。之后的读取不需要网络往返。

加入 `spring-cloud-starter-loadbalancer` 后，`@LoadBalanced` 客户端从 CoSky 获取实例，由 Spring Cloud 自己的算法选择。

## 权重

权重为 `0` 的实例仍然注册，但不接收流量，用来摘流：负载均衡器会排除它，`DiscoveryClient` 仍会列出它。Kotlin 客户端的负载均衡器按权重比例随机选择。Spring Cloud LoadBalancer 默认的轮询对其他权重一视同仁。

运维人员也可以对应用注册的实例这样设置，效果持续到应用重新注册为止，也就是重启或丢失租约之前；运维人员修改的 metadata 也一样，届时应用注册的是它自己的值。要让实例在这些情况下仍保持摘流，请设置应用自己的权重，使用 starter 时为 `cosky.registry.weight: 0`。

## 固定实例

不挂租约的 Instance 会一直保留，直到有人删除它。适用于无法自行注册的对象，比如数据库：

```bash
curl -X PUT localhost:8080/v1/namespaces/prod/instances/orders-db \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"instance":{"service":"orders-db","endpoint":{"scheme":"tcp","host":"10.0.0.5","port":3306}}}'
```

Dashboard 把实例标为 **Leased** 或 **Fixed**。没有任何机制检查固定实例是否存活。

## 把实例换到另一个服务

实例始终属于创建时的服务。写入其他服务会被拒绝，返回 `INVALID_ARGUMENT`（HTTP 400）：需要先删除实例，再重新创建。默认的实例名包含服务名，所以只有自定义名称时才会遇到。应用用这样的名称注册到新服务时，在旧注册消失之前都会被拒绝；如果旧进程没有正常退出，最多要等其租约 TTL 的 4/3（默认 40 秒）。

## 出故障时

CoSky 宁可保留一个过期的实例，也不错删活着的实例，所以调用方应该重试并使用熔断。

| 故障 | 应用看到什么 |
|---|---|
| server 不可达 | 继续读取最后的视图；健康指示器 `cosky` 保持 `UP`，并带 `connection: DEGRADED`，因为重启也没有帮助。 |
| server 不可用时重启 | 从磁盘[快照](./sdk.md#快照)恢复视图。 |
| server 或网络中断超过 TTL | 回收器恢复后等待 30 秒，让存活的客户端有机会续约，而不是被移除。 |
| Redis Cluster 的一个分片故障，其他分片正常 | 其他分片上的 namespace 照常回收。故障分片上的 namespace 在它最后一次失败 30 秒后才回收，那时它们的客户端已能续约。server 到分片的连接断开时，访问它立即失败；集群把它标记为下线之后也是。主节点挂起而连接未断，比如进程卡住或主机消失时，在集群标记它下线之前，也就是集群的 node timeout（默认 15 秒）内，每次访问都要等满 5 秒的[命令超时](./properties.md#存储)：这期间所有 namespace 暂停回收，因为回收器无法把它与整个存储挂起区分开。 |
| 一个 namespace 超过一半的租约同时到期（默认要求该 namespace 至少有 10 个租约） | 暂停回收，因为这看起来像网络分区。比例回落后恢复，最多暂停 5 分钟。 |
| Redis 故障切换并丢失最近的写入 | 每个副本都会发现 revision 回退，客户端从新的快照重新开始。丢失的写入不会回来。 |

这些都可以在 [`cosky.lease`](./properties.md#租约) 下配置。在这样的暂停期间真正崩溃的进程，最多会多列出 5 分钟。

## 谁在调用谁

客户端 watch 一个服务就算作依赖它。[Dashboard](./dashboard.md) 的拓扑图和 [`/v1/namespaces/{ns}/views/topology`](./rest-api.md#视图) 显示这些边，使用 `spring.application.name` 作为名称，没有时使用登录主体。最后一个副本看到 watch 之后 90 秒这些边就会过期，所以已停止的消费者会自行消失。
