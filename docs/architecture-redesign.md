# CoSky 目标架构重设计(不考虑兼容性)

> 基于 `main@bc6e873`(v6.2.0)代码审查。目标是回答:**如果今天从零开始做 CoSky,它应该长什么样?**
>
> 状态:已按本方案交付 CoSky 8.0(当前 `8.0.x`),决策记录见 §1(D1–D47),详细设计见 §7;实施计划、发版与历史进度见 [roadmap.md](roadmap.md)。
> 2026-10-30 架构审查后新增 D19–D26,其后至 8.0 GA 期间陆续新增 D27–D47;审查与修订记录见 [roadmap.md §6](roadmap.md#6-设计问题)。

---

## 0. 结论先行

当前 CoSky 的本质是 **"Redis 就是服务端,Lua 脚本就是协议,每个业务进程都是一个胖客户端"**。
`cosky-rest-api` 只是挂在同一个 Redis 上的管理后台。这个选择换来了"零部署、极低延迟",
但它把控制面最核心的四件事——**协议、一致性、存活判定、权限**——摊到了每个客户端和 Redis 键结构上。

目标架构:

> **在 Redis 之上加一层轻量控制面服务。CoSky 是一个"带版本号的资源存储 + 可续传 Watch + 租约"的服务,
> 客户端只说协议,不碰存储。**

保留"用现成 Redis 就能跑"的轻量定位;不自研一致性协议,不做第二个 Nacos / etcd。

```
业务进程 (client, 本地快照落盘)
      │  gRPC 双向流: Watch + 租约保活
      ▼
server × N (无状态, 水平扩容)
  ├─ 统一鉴权 (ServiceAccount token / OIDC)
  ├─ Resource Service (CAS 写)
  ├─ Watch Cache (内存全量 + 事件窗口)
  └─ Lease Reaper (Redis 锁选主)
      │  通用 apply 脚本 + Redis Stream
      ▼
Redis (只有 server 可访问)
```

---

## 1. 决策记录

| # | 决策 | 结论 | 理由 |
|---|---|---|---|
| D1 | 是否引入独立服务端 | **引入** | 数据面鉴权、多语言、可续传 Watch、服务端回收都以此为前提;写多一跳,读走本地快照不受影响 |
| D2 | 存储 | **Store SPI;只实现 Redis(+ 测试用内存实现),不做内嵌 Raft** | "直接用已有 Redis"是 CoSky 唯一差异点;Redis 持久性风险以文档 + 时间线分叉检测缓解(§6.4),PostgreSQL 实现作为未来选项 |
| D3 | 协议 | **gRPC 数据面 + REST/JSON 管理面,同一份 `.proto`** | 租约保活与 Watch 天然是长连接双向流;REST 由 proto 映射,保证只有一套契约 |
| D4 | 分片 | **namespace = 分片单位(一个 Redis slot),写为显式约束** | 控制面数据小、写少;读与扇出由 server Watch Cache 承担,Redis 负载与 server 副本数成正比而非业务进程数 |
| D5 | 身份 | **内置最小集(bootstrap admin + ServiceAccount + Role/RoleBinding),人员走 OIDC** | 删除自建用户/密码/锁定/改密;权限对象本身是资源,复用存储、Watch、审计 |
| D6 | 直连 Redis 模式 | **不保留** | 双模式会让两套语义长期共存 |
| D7 | 不做的事 | 自研一致性协议、多数据中心同步、服务端托管业务规则 | 控制面只存数据、推送变更 |
| D8 | 模块目录 | **去掉 `cosky-` 前缀**(`api/`、`server/` …);发布的 Maven artifactId 仍为 `cosky-*`。随产品发布的模块在根目录,辅助构建和测试的模块按角色归入 `platform/`(`bom`、`dependencies`)和 `testing/`(`test`、`conformance-test`、`code-coverage-report`),项目路径(`:bom` …)不变 | 目录简洁;Maven 坐标需全局可辨识,由根构建脚本统一加前缀(§3.1);根目录一眼看出产品由哪些模块组成 |
| D9 | 异步模型 | **Kotlin 协程优先**(`suspend` / `Flow` / `StateFlow`);Reactor 只出现在适配层 | 协程是 Kotlin 原生模型,代码顺序可读、取消语义结构化;grpc-kotlin 原生协程;Reactor 仅用于对接只提供 Reactor API 的外部框架(§3.2) |
| D10 | Spring 配置加载 | **Spring Boot ConfigData API**(`spring.config.import=cosky:…`),不再使用 bootstrap 上下文 | Spring Boot 推荐方式,无需 Spring Cloud bootstrap(§7.7) |
| D11 | Dashboard 部署 | **server 托管静态资源(单镜像)**,同时支持独立部署 | 部署最简;Dashboard 只依赖公开 REST API |
| D12 | 审计 | **结构化审计日志**,server 不存储审计数据 | 交给运维日志系统;变更追溯由 `updated_by` + Config 历史提供(§7.8) |
| D13 | 删除 namespace | **只允许删除空 namespace** | 防止误删整片数据(§7.2) |
| D14 | Java 门面 | **推迟到 8.1** | Spring 用户经 starter 使用,8.0 聚焦核心 |
| D15 | server gRPC 接入 | **Spring gRPC** | 与 Spring Boot 生命周期、配置、可观测性统一(§7.4) |
| D16 | 性能目标 | **采纳 §7.10** | 作为 W4a 验收标准 |
| D17 | proto 命名 | **遵循 buf STANDARD**(枚举值前缀、服务 `Service` 后缀),仅豁免 `Get` 直接返回资源 | proto 枚举值在包内共享命名空间,无前缀易冲突;Get 返回资源符合 AIP-131(§4.2) |
| D18 | OpenAPI | **混合生成**:schemas 由 proto 生成,paths 手写,构建时合并;server 打包这份文档,由 springdoc 在 `/v3/api-docs` 和 Swagger UI(`/swagger-ui.html`)提供,不由 springdoc 扫描路由另生成 | REST 路由无法由 RPC 自动推导,但 schema 必须与 proto 同步(§4.5);函数式路由扫描不出有用的文档,对外的文档只能是这一份 |
| D19 | Watch 时间线 | **`(epoch, revision)` 才是 Watch 位置**;epoch 是每 namespace 一个随机值,删除重建或丢写后更换,`from_epoch` 不一致即 `gone`;server 与客户端保留低频反熵 | 丢写后 revision 会被复用,只比较数字会让视图静默且永久分叉(§6.4)。namespace 重建后 revision 接着递增(§7.2),epoch 照样更换,所以旧位置同样得到 `gone` |
| D20 | 租约回收保护 | **恢复宽限 + 大比例到期暂停 + 单轮回收上限**;存储故障不等于租约丢失 | 控制面故障超过 TTL 后恢复时,到期的主要是存活进程的租约,不能把控制面故障放大成数据面故障(§6.2) |
| D21 | Redis 追尾 | **`PUBLISH` 提示 + 按 namespace 执行非阻塞 `tail.lua` + 兜底轮询**;`store-redis` 不使用阻塞命令 | Cluster 下跨 slot 的 `XREAD` 报 `CROSSSLOT`;每 namespace 一条阻塞连接则连接数随 namespace 增长;提示丢失只影响延迟(§6.1) |
| D22 | 键布局 | **只读元数据随对象持久化**(`ver`、Stream、历史);租约 TTL 单独保存,实例挂载集中在一个 Sorted Set;"无变化"基于确定性序列化 | Lua 无法解析 protobuf,脚本和事件必须能直接拿到审计与租约数据(§5.1) |
| D23 | 消息大小 | **单条消息按字节分开**:List / History 分页,Snapshot / Events 用 `more` 分块,上限 2 MiB | 5 万实例的全量约 50 MB,超过 gRPC 默认 4 MiB;批写事件和 Config 历史同样可能超限(§4.6) |
| D24 | 授权范围 | **RoleBinding 必须声明 namespace;`Rule.names` 按名称或服务收窄;租约只能由授予者续期和撤销** | 否则内置 `client` 无法限定 namespace,同 namespace 的账号能覆盖其他服务的 Instance、撤销其租约,D1 的数据面鉴权形同虚设(§7.8) |
| D25 | Namespace 生命周期 | **写入必须看到 slot 内的 `state = active`**;删除时原子判空并置 `terminating`;`hist:idx` 索引历史键 | `_system` 与业务 namespace 不在同一 slot,依赖缓存判空会丢数据,迟到的写入还会让已删除的 namespace 复活(§7.2) |
| D26 | 本地快照 | **定位为同盘重启的兜底**,k8s 中须挂持久卷才有效;路径含 `serverKey`;不加密,权限 `0600`,可关闭 Config 落盘 | 容器默认没有持久卷,不能承诺新进程可用旧视图;客户端没有地方安全存放密钥(§7.5、§9) |
| D27 | JVM 版本 | **基线 Java 21**,所有模块编译为 Java 21 字节码;**server 运行在 JDK 25** | 库的基线决定用户必须升级到哪个版本;server 是我们自己发布的镜像,可以直接用最新 LTS,紧凑对象头(JEP 519)等改进正好能减少 Watch Cache 的内存。server 不使用 Java 21 之后的 API,以便与其他模块保持同一工具链 |
| D28 | 虚拟线程 | **协程仍是编程模型(D9),虚拟线程是默认执行载体**:server 的请求处理与业务协程、所有阻塞操作都跑在虚拟线程上,不用 `Dispatchers.IO` 和平台线程池 | 协程负责结构化并发和取消,虚拟线程让偶发的阻塞不再占用平台线程,不必区分哪段代码可能阻塞(§3.2、§7.4)。Lettuce 的 Netty 事件循环不变,它本身不阻塞 |
| D29 | Watch 窗口 | **副本落后不是 `gone`**:同一 epoch 下 `from_revision` 大于副本 revision 时先挂起等它追上,最多 `read.min-revision-timeout`,超时以 `UNAVAILABLE` 结束流;副本加载时用 Stream 预填窗口;内存窗口与 Stream 默认最多 10,000 个事件(字节上限见 D36、D38) | 客户端的位置本身有效,发 `gone` 会把滚动重启变成一次集中重新 List。窗口只需覆盖重连间隙:5 万实例 10 分钟滚动约 170 事件/秒,窗口能撑约 60 秒;W4a 实测约 1,600 事件/秒时,只有投递达到每秒 16 万次才出现 `gone`,默认值保持 10,000(§6.1、§7.3、§7.10) |
| D30 | 拓扑 | **边作为软状态写入 Redis**:每个副本每 30 秒写一次,不经过 `rev` 和日志,不产生 Watch 事件,90 秒未刷新即失效;consumer 优先取客户端名,其次取认证主体 | 每个副本只见到自己的 watcher。向各副本扇出查询需要成员发现,只显示本副本数据会误导,推迟到 8.1 又比 6.x 少一项功能;多个应用共用 token 时,只靠主体分不开它们(§5.1、§6.3) |
| D31 | Redis 前提 | **启动时检查,不满足则拒绝启动**:淘汰策略必须是 `noeviction`,版本不低于 7.0;**不使用 `WAIT`**,改为建议 `min-replicas-to-write`;`KeepAliveResponse.attached_count` 让客户端发现丢失的注册并重新 Put | 淘汰会悄悄删数据。`WAIT` 在 Cluster 下要路由到键所在节点,也消除不了丢写。租约还在而实例已丢时续期一直成功,客户端需要一个信号;相比每个实例 Watch 自己(2 万注册就多 2 万 watcher),这个计数不增加扇出负担(§5.3、§6.2) |
| D32 | 回收时机 | **租约到期后再等 TTL 的三分之一才回收**;到期数不变,用于判断大比例到期 | 客户端每 TTL/3 续期一次,同一次分区切断的租约会在这段时间内陆续到期。若到期即回收,比例永远到不了门槛,D20 的暂停在真实分区时不起作用(W4a 故障注入发现)。等这一段,回收器在删除任何实例之前就能看到全部到期的租约。代价是死实例晚一点摘除:默认从 30 秒变成 40 秒(§6.2) |
| D33 | 6.x 迁移 | **整体切换,不做共存**:停止 6.x 写入,用 `cosky-migrate` 导入 Config,应用一起升级到 8.0 并重新注册;不提供桥接。server、client、starter 里没有 6.x 的任何痕迹,6.x 的键结构只有 `migration/` 模块知道 | 两代客户端互相看不见(6.x 直连 Redis,8.0 走 gRPC),分批升级只能靠同步进程。它要维护、要防回环、要翻译租约和权限的语义差异,换来的只是一段过渡期。代价是一次切换,由升级方承担;架构和代码保持干净 |
| D34 | Dashboard 登录配置 | **匿名接口 `GET /v1/auth/config`**:只返回 OIDC 的公开参数(`issuer`、`clientId`、`scopes`),未配置时为空;是否需要登录看 `GET /v1/me` 是否返回 401。独立部署的 Dashboard 经同源反向代理访问 server,server 不提供 CORS | 登录前浏览器拿不到任何配置。写进前端构建变量要按环境重新构建镜像,违背 D11;注入 `index.html` 则独立部署拿不到 |
| D35 | Instance 的服务 | **`spec.service` 创建后不可改,换服务要先删除再创建** | 按服务过滤的 watch 只看新对象,收不到旧服务的删除事件,否则旧服务的 watcher 要到下一次低频重建才发现实例已离开;由 server 合成删除事件要在所有路径上保留旧值,代价大于收益 |
| D36 | Watch 窗口的字节上限 | **内存窗口同时受事件数和字节数限制**(`cosky.watch.window-bytes`,每个 namespace 默认 64 MB),预填窗口时同样受限;读日志每次最多 128 条;Redis 日志的字节上限见 D38 | 事件数对大 Config 没有意义:10,000 个 1 MB 的事件是 10 GB,远超堆,而写入失败时看不出原因。掉出窗口只是重新 List,代价低。默认值高于 10,000 个实例事件的大小,以服务发现为主的负载不受影响 |
| D37 | 人员的登录会话 | **Dashboard 用 refresh token 在 ID token 到期前续期,退出时结束服务商的会话;server 首次用到时才连接服务商** | ID token 可能只有 5 分钟(Keycloak 默认),没有续期时人会反复被踢出并丢失编辑;退出时不结束服务商的会话,再次登录不需要密码;启动时依赖服务商,会让人员登录用的系统成为应用配置和服务发现的依赖。refresh token 存在 sessionStorage,与 ID token 暴露面相同,随标签页结束 |
| D38 | Redis 日志的字节上限 | **写日志的脚本自己裁剪**:`log:bytes` 记录日志的字节数,与日志在同一个脚本内更新;每次写入后从最旧的条目删起,直到条数和字节数都不超限,刚写入的 revision 总是保留;上限与内存窗口相同(`cosky.watch.window` 与 `window-bytes`)。**不再使用 `MAXLEN`** | `MAXLEN` 只按条数,也不告诉脚本删掉了多少字节,计数会漂移。1 MB 的 Config 写 800 次曾占用 825 MB。一次写入最多多删若干条,调低上限时逐步裁剪,不会长时间阻塞 Redis |
| D39 | Namespace 删除的决定点 | **删除先在 `_system` 中以 CAS 把 Namespace 对象标记为 `terminating`,再终止、清理、删除**;已标记的对象拒绝更新,不带 `expected_revision` 的更新按读到的 revision CAS;中途停下的删除由 reconciler 完成或撤销 | 对象与 namespace 的数据不在同一 slot,无法一起原子更新,检查与清理之间的并发更新会让删除先清空数据再报冲突(#1109)。标记让删除与更新在同一个 slot 内决出先后,代价是协议多一个只读字段(§7.2) |
| D40 | 重建 namespace 的 revision | **删除时 revision 随 `state` 墓碑保留,重建后接着递增**,epoch 照样更换 | 从 1 重来时,旧的 `If-Match`、`expected_revision`、`min_revision` 和分页游标会对上新对象(#1134)。只改存储的删除与重建,协议与客户端不变;只有连墓碑一起丢失时才会复用,与丢写同属 §6.4 接受的风险(§7.2) |
| D41 | starter 的客户端归属 | **每个应用一个客户端**:第一个导入在 bootstrap 上下文中创建,交给应用上下文随它关闭;启动在交接前失败时由运行监听器关闭 | 共享客户端让同一 JVM 中关闭一个应用就撤销另一个的实例,也让启动失败的应用留下仍在监听的客户端(#1139、#1140)。代价是同一 JVM 中每个应用多一条连接(§7.7) |
| D42 | 管理员摘流的持续时间 | **持续到应用重新注册**;租约回收时实例已删除,重新注册用应用自己的值;要持久摘流,修改应用的注册权重 | 保留管理修改需要客户端跟踪服务端状态,或服务端另存覆盖值,都是新机制(#1093)(§6.2) |
| D43 | Namespace 删除的代际 | **标记时在对象上记下 namespace 当前的 epoch(只读字段 `terminating_epoch`),终止与清理都在数据 slot 内原子校验它**;epoch 已不同返回 `SUPERSEDED` 并撤销标记;清理最后才删 epoch,中断后可按同一 epoch 继续;reconciler 删除对象按标记后的 revision CAS | 终止与清理只认名字时,迟到的删除或恢复会作用到重建后的新一代:删掉新对象,或清空新一代的历史(#1155)。复用 epoch 不增加新的存储概念;代价是删除恰好遇上反熵替换 epoch 时以冲突失败,重试即可(§7.2) |
| D44 | REST 错误体 | **RFC 9457 problem details**,`code`、`reason` 与 ErrorDetail 的成员作为扩展成员;直接替换原先的 `{status, message, detail}`,不并存(维护者决定,2026-11-14) | 标准格式便于通用工具和客户端处理;原格式的 `status`(gRPC code 名)和 `detail`(对象)与 RFC 的类型冲突,无法兼容叠加;RC 之前不作兼容性承诺 |
| D45 | 接入凭据 | **每个 namespace 自带一个默认 ServiceAccount**:与 namespace 同名,绑定内置 `client` 角色、只限这个 namespace,由 server 随 namespace 创建和删除;默认开启,`cosky.auth.namespace-accounts=false` 关闭。另加内置角色 `service`:只能写与自己同名的服务的 Instance(维护者决定,2026-11-22) | 每个服务一个账号、一个绑定、一个 token,接入成本太高;而 `client` 本来就允许写任意服务的 Instance,分账号换来的只有审计和单独吊销。一个环境一个 token 不依赖任何运行平台。默认账号只对创建它的那一代 namespace 有效,删除重建后旧 token 进不了新的一代;要隔离时给服务建同名账号、绑定 `service`,不必写自定义 Role(§6.3、§7.8) |
| D46 | 授权不能越权 | **只能授予自己已持有的权限**(参照 Kubernetes RBAC 的 escalate / bind):写 Role 要持有它的每条规则,在规则列出的每个 namespace 中;写 RoleBinding 要在绑定的 namespace 中持有所绑角色的规则(角色不存在时按 `admin` 计);为 ServiceAccount 创建 token 要持有该账号的全部规则。按 `_system` 在存储最新写入时的规则判断,否则 `PERMISSION_DENIED` 并说明缺哪一项。admin 与 server 自己写入的默认账号不受影响(维护者决定,2026-11-25) | 此前能写 Role、RoleBinding 或 ServiceAccount 的账号可以给自己任何角色,包括 `admin`,这些权限实际上等于 admin,文档只能要求“只授予管理员”。RC 冻结的是用户依赖的行为,之后再收紧是可见的变化;按副本视图判断时,还没看到权限被收回的副本可以被用来越权(§7.8) |
| D47 | 关闭鉴权与 bootstrap token 的强度 | **对 Redis 存储关闭鉴权时启动记 ERROR**,gauge `cosky_auth_enabled` 报告 1/0,但照常启动;**bootstrap token 的 secret 至少 22 个 base62 字符**(约 128 位),开启鉴权时每次启动都校验格式和长度,不合格以 StartupFailure 拒绝启动,不打印 token(维护者决定,2026-11-25) | 关闭鉴权后所有调用者都是 admin,此前不留任何痕迹;拒绝启动会堵死找回管理员 token 的最后一条路(§6.3)。store 丢失全部数据时 reconciler 在运行中按 bootstrap token 重建管理员(§7.2),那时没有人能看到它太弱,所以没用到时也要校验 |

---

## 2. 现状问题诊断

### 2.1 没有服务端:协议 = Redis 键结构 + Lua

- `RedisServiceRegistry` / `RedisConfigService` 在**业务进程内**执行 `registry_register.lua`、`config_set.lua` 等脚本。
- 键规则同时存在于 Kotlin(`DiscoveryKeyGenerator`、`ConfigKeyGenerator`)和 Lua(`discovery_lib.lua`、`config_lib.lua`),
  需要 `DiscoveryLuaKeysTest` 保证两边同步——"协议没有唯一定义"的直接症状。
- 结果:只能有 JVM 客户端;任何 schema 演进都是全体客户端的破坏性升级;每个业务进程持有 Redis 凭证,
  **数据面没有鉴权**,`cosky-rest-api` 的 RBAC / 审计只保护了 Dashboard。

### 2.2 事件模型:无版本、可丢、需要回读

- Redis Pub/Sub 是 at-most-once,断线期间事件丢失,`ReactiveWatchCache` 因此带 5 分钟全量 resync 兜底。
- 事件只携带操作名,`applyInstanceChanged` 必须回读 Redis:一次变更 × N 个订阅者 = N 次回读。
- `Snapshot.version` 是本地计数器,不是全局 revision,无法续传、无法比较视图一致性。
- 实例事件用 `PSUBSCRIBE`,再从频道名反解 `svc@schema#host#port`——身份编码进字符串再解析回来。

### 2.3 存活模型:心跳被当作状态变更

- 每实例一个 TTL key、每实例独立续期,写放大 O(实例数)。
- 续期改变 `ttlAt` 于是成了事件,又引入 `__last_renew_pub_ttl_at` 节流,客户端再按本地时钟过滤过期实例。
- 过期回收由 `RenewInstanceService` 在客户端续期后顺手触发,依赖"恰好有活着的租户"。

### 2.4 手工维护的派生索引

一次注册同时维护 `svc_idx`、`svc_stat`、`svc_itc_idx`、`svc_itc`、`svc_itc_exp`;`svc_stat` 由
`StatServiceScheduler`(带分布式锁)定时重算并持久化;拓扑由客户端在发现时顺手写入。派生数据被当成了事实。

### 2.5 扩展性的隐性上限

默认 namespace `cosky-{default}` 的哈希标签把整个 namespace 钉在一个 slot;`registry_reap.lua` 等脚本
拼接未声明在 `KEYS` 的键,只因哈希标签才在 Cluster 下"碰巧可用"。Pub/Sub 订阅数与业务进程数线性相关。

### 2.6 领域模型与 API 形态

`ServiceInstance` 接口 + 委托 + `NOT_FOUND` 哨兵 + `withXxx` 扩展是一个被拆开的 data class;元数据与系统字段
靠 `_`/`__` 前缀混在同一 Hash;每个方法传 `namespace: String`;`Mono<Boolean>` 混淆"失败/无变化";
配置格式由 configId 扩展名推断。

### 2.7 模块边界

`cosky-core` 混合领域、存储工具和缓存原语;`cosky-config` / `cosky-discovery` 接口与 Redis 实现、
3 种负载均衡变体放在一起;`cosky-rest-api` 混合服务端、IAM、审计、统计调度和 Dashboard 静态资源,
用户/角色/审计各有一套 Lua。

---

## 3. 目标架构总览

### 3.1 模块

| 目录 | Maven artifactId | 职责 | 依赖 |
|---|---|---|---|
| `api/` | `cosky-api` | `.proto`、生成的 Kotlin/gRPC 代码、资源校验规则、错误码 | 无 |
| `client/` | `cosky-client` | 连接、认证、List/Watch、租约保活、快照落盘、负载均衡;无 Spring、无 Redis | `api` |
| `spring-boot-starter/` | `cosky-spring-boot-starter` | 配置 PropertySource + 刷新、Spring Cloud Discovery/Registry,合并为一个 starter | `client` |
| `server/` | `cosky-server` | gRPC + REST、AuthN/Z、Resource Service、Watch Cache、Lease Reaper、派生视图 | `api`、`store` |
| `store/` | `cosky-store` | Store SPI + 内存实现(测试与 `--dev` 模式) | `api` |
| `store-redis/` | `cosky-store-redis` | Redis 实现,**唯一含 Lua 的模块** | `store` |
| `testing/conformance-test/` | `cosky-conformance-test` | Store SPI 与协议一致性测试套件 | `store`、`client` |
| `migration/` | `cosky-migration` | 把 6.x Redis 中的 Config 导入 8.0,并报告需要手工重建的内容(D33);命令行工具 `cosky-migrate` | `api` |
| `platform/bom/`、`platform/dependencies/`、`testing/test/` | `cosky-bom` … | 同现状,去前缀;项目路径仍是 `:bom`、`:dependencies`、`:test` | — |
| `dashboard/`、`examples/`、`wiki/` | — | Dashboard 只调用 server 公开 REST API,客户端由 OpenAPI 生成 | — |

删除:`cosky-core`、`cosky-config`、`cosky-discovery`、`cosky-spring-cloud-core`、两个独立 starter、`cosky-rest-api`。

根 `build.gradle.kts` 统一处理前缀。`archivesName` 只影响 jar 文件名,不影响 `maven-publish` 的坐标,所以 `artifactId` 要显式设置:

```kotlin
configure(publishProjects) {
    val coskyArtifactId = "cosky-${project.name}"
    configure<BasePluginExtension> { archivesName = coskyArtifactId }
    // publishing.publications:create<MavenPublication>(...) { artifactId = coskyArtifactId }
}
```

### 3.2 异步模型与适配层边界

**核心层**(`api`、`store`、`client`、`server` 的领域与服务代码)只使用协程:单值 `suspend fun`,
流式 `Flow`,可观察状态 `StateFlow`。**禁止依赖 `reactor-core`。**

| 适配点 | 位置 | 方式 |
|---|---|---|
| Redis 驱动 | `store-redis` | 直接使用 Lettuce 的 async API,通过 `kotlinx.coroutines.future.await` 挂起;我们的代码不出现 Reactor,对外只暴露 `Store` 的协程接口 |
| gRPC | `server`、`client` | grpc-kotlin 生成协程 stub,天然无 Reactor |
| REST / SSE | `server` | Spring WebFlux 的协程支持(`suspend` handler、返回 `Flow` 的 SSE),业务代码不出现 `Mono` / `Flux` |
| Spring Cloud 发现 | `spring-boot-starter` | `ReactiveDiscoveryClient` 要求 `Flux`:在适配类中用 `flow.asFlux()` 转换 |
| 虚拟线程(D28)| `server`、`client` | 协程运行在 `Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher()` 上,替代 `Dispatchers.IO` 和平台线程池 |
| Spring 配置加载 | `spring-boot-starter` | Spring Boot ConfigData API(`spring.config.import=cosky:…`,§7.7)是阻塞接口:优先读本地快照,否则 `runBlocking { withTimeout(..) }` |
| Java 调用方 | `client` 可选门面 | `CoSkyJavaClient` 以 `CompletableFuture`(`future {}`)暴露;Spring 用户无需使用 |

边界由构建保证:Detekt `ForbiddenImport` 规则禁止 `reactor.*` 出现在 `store-redis`、`spring-boot-starter`
以及 `server` 的 `..adapter..` 包之外。

### 3.3 资源模型

所有东西都是资源,共享一套元数据、存储和 Watch 机制:

| Kind | 作用域 | 说明 |
|---|---|---|
| `Namespace` | 全局(存于 `_system`) | 分片单位 |
| `Config` | namespace | 期望状态;保留历史 |
| `Instance` | namespace | 可挂租约;租约过期即删除 |
| `ServiceAccount` | 全局 | SDK 身份,存 token 哈希 |
| `Role` / `RoleBinding` | 全局 | 授权规则与绑定 |

**Service 不再是资源**:服务 = 实例按 `spec.service` 分组得到的派生视图,`svc_idx` 消失。

---

## 4. API 设计(`api/`)

### 4.1 资源定义

```protobuf
syntax = "proto3";
package cosky.v1;

import "google/protobuf/timestamp.proto";

message ObjectMeta {
  string namespace = 1;                       // Namespace/ServiceAccount/Role/RoleBinding 为 "_system"
  string name = 2;
  int64 revision = 3;                         // 最后修改它的 namespace revision(只读)
  int64 create_revision = 4;                  // 只读
  map<string, string> labels = 5;
  google.protobuf.Timestamp created_at = 6;   // 只读
  google.protobuf.Timestamp updated_at = 7;   // 只读
  string updated_by = 8;                      // 只读,写入者身份 = 审计链
  int64 lease = 9;                            // 仅 Instance 可设置
}

message Resource {
  ObjectMeta meta = 1;
  oneof spec {                                // kind 由 oneof 决定
    NamespaceSpec namespace = 10;
    ConfigSpec config = 11;
    InstanceSpec instance = 12;
    ServiceAccountSpec service_account = 13;
    RoleSpec role = 14;
    RoleBindingSpec role_binding = 15;
  }
}

enum Kind {
  KIND_UNSPECIFIED = 0;
  KIND_NAMESPACE = 1;
  KIND_CONFIG = 2;
  KIND_INSTANCE = 3;
  KIND_SERVICE_ACCOUNT = 4;
  KIND_ROLE = 5;
  KIND_ROLE_BINDING = 6;
}

message NamespaceSpec {
  string description = 1;
  bool terminating = 2; // 只读:删除已开始,不再接受修改(§7.2)
  string terminating_epoch = 3; // 只读:删除针对的 epoch;重建的 namespace 不受它影响(§7.2,D43)
}

enum ConfigFormat {
  CONFIG_FORMAT_UNSPECIFIED = 0;
  CONFIG_FORMAT_YAML = 1;
  CONFIG_FORMAT_PROPERTIES = 2;
  CONFIG_FORMAT_JSON = 3;
  CONFIG_FORMAT_TEXT = 4;
}

message ConfigSpec {
  ConfigFormat format = 1;                    // 显式声明,不再由名称扩展名推断
  string content = 2;                         // ≤ 1 MiB
  string sha256 = 3;                          // server 计算,只读
}

message Endpoint {
  string scheme = 1;                          // http / https / grpc ...
  string host = 2;
  int32 port = 3;
}

message InstanceSpec {
  string service = 1;                         // 创建后不可改(§7.1)
  Endpoint endpoint = 2;
  optional int32 weight = 3;                  // 未设置 = 1(由 server 填充);0 = 摘流量但保留注册
  map<string, string> metadata = 4;           // 用户数据,与系统字段物理隔离;≤ 64 项
}

message ServiceAccountSpec {
  string description = 1;
  repeated TokenRef tokens = 2;               // 最多 2 个,支持轮换
}
message TokenRef {
  string id = 1;
  string sha256 = 2;                          // 只存哈希;明文仅在创建时返回一次
  google.protobuf.Timestamp expires_at = 3;
}

enum Verb {
  VERB_UNSPECIFIED = 0;
  VERB_GET = 1;                               // 含 List
  VERB_WATCH = 2;
  VERB_PUT = 3;
  VERB_DELETE = 4;
}
message Rule {
  repeated Kind kinds = 1;
  repeated string namespaces = 2;             // 支持 "*"
  repeated Verb verbs = 3;
  repeated string names = 4;                  // 空 = 全部;否则为精确值或以 * 结尾的前缀(§7.8)
}
message RoleSpec { string description = 1; repeated Rule rules = 2; }

message Subject {
  enum Type { TYPE_UNSPECIFIED = 0; TYPE_SERVICE_ACCOUNT = 1; TYPE_USER = 2; TYPE_GROUP = 3; }
  Type type = 1;
  string name = 2;                            // USER/GROUP 来自 OIDC claim
}
message RoleBindingSpec {
  string role = 1;
  repeated Subject subjects = 2;
  repeated string namespaces = 3;             // 必填;与 Rule.namespaces 取交集,"*" 不增加限制
}
```

### 4.2 命名约束

| 对象 | 规则 | 说明 |
|---|---|---|
| namespace | `^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$` | 不含 `{ } :`,哈希标签安全;`_system` 为保留名 |
| Config name | `^[A-Za-z0-9._/-]{1,253}$`,且按 `/` 切分后**不得有空段、`.` 或 `..`**(即不得以 `/` 开头或结尾、不得含 `//`) | 允许路径式命名;REST 路径中的 `/` 须编码为 `%2F`(§4.5) |
| service | `^[a-z0-9]([-a-z0-9.]{0,61}[a-z0-9])?$` | DNS 风格 |
| Instance name | `^[A-Za-z0-9._-]{1,253}$`,且不得为 `.` 或 `..` | 默认 `<service>_<host>_<port>`,非法字符替换为 `_`(合法 host 中只有 IPv6 的 `:`):合法的 service、host、端口都不含 `_`,第一个和最后一个 `_` 分开三段,host 中的 `_` 只能来自 `:`,所以不同端点不会同名(`-` 做不到,service 与 host 自身都含 `-`);超过 253 字符时截去 host 的末尾,在端口前加上完整名称的 64 位 FNV-1a 摘要,端口不丢;客户端可自定义 |
| ServiceAccount / Role / RoleBinding name | 同 service:`^[a-z0-9]([-a-z0-9.]{0,61}[a-z0-9])?$` | DNS 风格,≤ 63 |
| label / metadata key | `^[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?$` | 长度见 §7.1 |
| Endpoint host | 合法 RFC 1123 主机名、IPv4 或 IPv6 字面量 | IPv6 不带方括号 |
| description(各 Spec) | ≤ 1024 字符 | |

proto 命名遵循 buf `STANDARD` 规则:枚举值带类型前缀(`KIND_CONFIG`、`VERB_GET`),服务名带 `Service` 后缀。
唯一例外是 `RPC_RESPONSE_STANDARD_NAME`:`ResourceService.Get` 直接返回 `Resource`(Google AIP-131)。

### 4.3 gRPC 服务

```protobuf
service ResourceService {
  rpc Get(GetRequest) returns (Resource);
  rpc List(ListRequest) returns (ListResponse);
  rpc Put(PutRequest) returns (PutResponse);
  rpc Delete(DeleteRequest) returns (DeleteResponse);
  rpc History(HistoryRequest) returns (HistoryResponse);   // 仅 Config
}

message ResourceKey { string namespace = 1; Kind kind = 2; string name = 3; }

message GetRequest  { ResourceKey key = 1; int64 min_revision = 2; }   // min_revision: 读己之写
message ListRequest {
  string namespace = 1; Kind kind = 2;
  map<string, string> label_selector = 3;
  string service = 4;                                                  // Instance 过滤
  int64 min_revision = 5;
  int32 page_size = 6;                                                 // 0 = 默认 500,最大 1000
  string page_token = 7;                                               // 上一页的 next_page_token;空 = 第一页
}
message ListResponse {
  repeated Resource items = 1;
  int64 revision = 2;                                                  // 每一页都是第一页的 revision(§4.6)
  string epoch = 3;                                                    // revision 只在同一 epoch 内可比较
  string next_page_token = 4;                                          // 空 = 最后一页
}

message PutRequest {
  Resource resource = 1;
  int64 expected_revision = 2;   // 0 = 不校验;-1 = 必须不存在;>0 = CAS
}
message PutResponse {
  int64 revision = 1;            // 对象写入后的 revision:有变化时是新 revision,无变化时是对象已有的 revision(§4.5)
  bool changed = 2;              // 内容未变时 false,不产生新 revision、不发事件
}

message DeleteRequest  { ResourceKey key = 1; int64 expected_revision = 2; }
message DeleteResponse { int64 revision = 1; bool deleted = 2; }   // deleted = false:对象不存在,revision 是应答时 namespace 的 revision

message HistoryRequest  { ResourceKey key = 1; int32 limit = 2; string page_token = 3; }   // limit 为 0 或超过 history-size 时按 history-size 截断
message HistoryResponse { repeated Resource revisions = 1; string next_page_token = 2; }  // 新 → 旧

service WatchService {
  rpc Watch(stream WatchRequest) returns (stream WatchResponse);   // 一条流复用多个 watch
}

message WatchRequest {
  oneof request {
    Create create = 1;
    Cancel cancel = 2;
  }
  message Create {
    int64 watch_id = 1;                 // 客户端分配
    string namespace = 2;
    Kind kind = 3;
    string name = 4;                    // 为空 = 该 kind 全部
    string service = 5;                 // Instance 按服务过滤
    int64 from_revision = 6;            // 0 = 先推送当前全量,再推增量
    string from_epoch = 7;              // from_revision > 0 时必填;与当前 epoch 不同则返回 gone
  }
  message Cancel { int64 watch_id = 1; }
}

message WatchResponse {
  reserved 5; reserved "gone";          // 原 int64 gone,由 position_gone 取代
  int64 watch_id = 1;
  oneof payload {
    Snapshot snapshot = 2;              // from_revision = 0 时的初始全量
    Events events = 3;                  // 同一 revision 的事件,可能分多条消息
    int64 progress = 4;                 // 进度书签:当前已追到的 revision,空闲时周期发送
    Canceled canceled = 6;              // server 结束单个 watch,流与其他 watch 不受影响
    Gone position_gone = 7;             // 位置无法续传,该 watch 结束;客户端重新 List 或不带位置重新 Watch(§7.3)
  }
  // Create 被拒(WATCH_QUOTA_EXCEEDED)、namespace 被删除(NAMESPACE_NOT_FOUND)或失去权限(PERMISSION_DENIED),§7.2 / §7.3
  message Canceled { string message = 1; ErrorDetail detail = 2; }
  message Gone { int64 earliest_revision = 1; string epoch = 2; GoneReason reason = 3; }   // 现在最早可续传的 revision 及其 epoch
  message Snapshot { repeated Resource items = 1; int64 revision = 2; string epoch = 3; bool more = 4; }   // more:还有分块(§4.6)
  message Events { int64 revision = 1; repeated Event events = 2; bool more = 3; }                       // more:同一 revision 还有事件
  message Event {
    enum Type { TYPE_UNSPECIFIED = 0; TYPE_PUT = 1; TYPE_DELETE = 2; }
    Type type = 1;
    Resource resource = 2;              // DELETE 时 spec 为删除前的最后状态,revision / updated_at / updated_by 为删除操作
  }
}

enum GoneReason {                       // COMPACTED 到 REGRESSION 是 cosky_watch_gone_total 的 reason(§7.9)
  GONE_REASON_UNSPECIFIED = 0;          // 不属于以下任何一种
  GONE_REASON_COMPACTED = 1;            // 创建时 from_revision 早于窗口
  GONE_REASON_SLOW = 2;                 // 跟随过程中掉出窗口
  GONE_REASON_EPOCH = 3;                // epoch 已更换
  GONE_REASON_REGRESSION = 4;           // 位置来自已丢失的时间线(D29)
  GONE_REASON_PERMISSION = 5;           // 主体的可见范围变了,watch 从快照重新开始(§7.3)
}

service LeaseService {                                                // 授权见 §7.8
  rpc Grant(GrantRequest) returns (GrantResponse);
  rpc KeepAlive(stream KeepAliveRequest) returns (stream KeepAliveResponse);
  rpc Revoke(RevokeRequest) returns (RevokeResponse);
}

message GrantRequest  { string namespace = 1; int32 ttl_seconds = 2; }   // 默认 30,范围 [5, 300]
message GrantResponse { int64 lease = 1; int32 ttl_seconds = 2; }
message KeepAliveRequest  { string namespace = 1; int64 lease = 2; }
message KeepAliveResponse { int64 lease = 1; int32 ttl_seconds = 2; int32 attached_count = 3; }    // ttl_seconds = 0 表示租约已不存在;流以 UNAVAILABLE 结束不代表租约丢失
message RevokeRequest  { string namespace = 1; int64 lease = 2; }
message RevokeResponse {}

service ViewService {                                                 // 派生只读视图;只有拓扑的边落库,且是软状态(D30)
  rpc Services(ServicesRequest) returns (ServicesResponse);        // 服务列表 + 实例数
  rpc Topology(TopologyRequest) returns (TopologyResponse);        // consumer → producer 边
  rpc Stats(StatsRequest) returns (StatsResponse);
}
// Services / Topology 的请求带 page_size(0 = 不限条数,只按字节分页)和 page_token,响应带 next_page_token(§4.6)

// ServiceAccount token 端点的请求体与响应体(仅 REST,§4.5、§7.8)
message CreateTokenRequest  { google.protobuf.Timestamp expires_at = 1; }
message CreateTokenResponse { string id = 1; string token = 2; google.protobuf.Timestamp expires_at = 3; int64 revision = 4; }
message RevokeTokenResponse { int64 revision = 1; bool deleted = 2; }
```

### 4.4 错误码(gRPC status ↔ HTTP)

| 场景 | gRPC | HTTP |
|---|---|---|
| 不存在 | `NOT_FOUND` | 404 |
| revision 不匹配 | `ABORTED`(detail `REVISION_CONFLICT`,带当前 revision) | 409 |
| 租约不存在/已过期 | `FAILED_PRECONDITION`(detail `LEASE_NOT_FOUND`) | 412 |
| 删除非空 namespace | `FAILED_PRECONDITION`(detail `NAMESPACE_NOT_EMPTY`) | 409 |
| 单条流 watch 数超限 | `RESOURCE_EXHAUSTED`(detail `WATCH_QUOTA_EXCEEDED`) | 429 |
| 未认证 / 无权限 | `UNAUTHENTICATED` / `PERMISSION_DENIED` | 401 / 403 |
| 参数非法 | `INVALID_ARGUMENT` | 400 |
| `min_revision` 等待超时 | `DEADLINE_EXCEEDED` | 504 |
| 存储不可用 | `UNAVAILABLE`(detail `STORE_UNAVAILABLE`) | 503 |
| OIDC 提供方或其密钥连不上 | `UNAVAILABLE`(detail `IDENTITY_PROVIDER_UNAVAILABLE`) | 503 |
| 本副本仍在加载该 namespace,或落后于请求的位置 | `UNAVAILABLE`(detail `REPLICA_NOT_READY`,带 namespace) | 503 |
| revision 回退 | `UNAVAILABLE`(detail `REVISION_REGRESSION`) | 503 |

HTTP 状态按**错误原因**映射,而不是按 gRPC code 一刀切;未带 CoSky 原因的 gRPC code 按 `google.rpc.Code` 的标准映射。
四个 `UNAVAILABLE` 原因对客户端的含义相同:换一个端点或稍后重试;分开是为了让运维看出该查存储、身份提供方还是这个副本。

**条件请求返回 409**:`If-Match` / `If-None-Match` 不满足时返回 409 `REVISION_CONFLICT`,而不是 RFC 9110 规定的 412。这是有意的偏离,与 Kubernetes 一致:
冲突在 revision 上,原因和 detail 与 gRPC 相同,客户端只需认一种状态。412 只留给 `LEASE_NOT_FOUND`。

**违规字段**:`FieldViolation.field` 在两种协议上都是请求消息中的 proto 字段路径。REST 适配层把自己的参数名映射过去:查询参数和请求头用它设置的字段
(`pageSize` → `page_size`、`pageToken` → `page_token`、`minRevision` → `min_revision`、`labelSelector` → `label_selector`、
`If-Match` / `If-None-Match` → `expected_revision`、`toRevision` → `to_revision`、`expiresAt` → `expires_at`、Watch 的参数 → `create.kind` 等),
请求体用它承载的字段(Put 为 `resource`,请求体中不存在的成员给出完整路径,如 `resource.meta.lables`)。

REST 的错误体是 RFC 9457 problem details(`application/problem+json`,D44):`type` 每个原因一个,指向 REST API 文档中该原因的行;`title` 是原因的文字,`status` 是 HTTP 状态,`detail` 是这一次的说明,`instance` 是请求路径;扩展成员 `code` 是 gRPC code,`reason` 是原因,ErrorDetail 中该原因带的成员(如 `revisionConflict`)与它们并列。不是 CoSky 原因的错误(如路径不存在)同样是 problem details,类型为 `about:blank`。

### 4.5 REST 映射

| 方法 | 路径 | 对应 |
|---|---|---|
| GET | `/v1/namespaces/{ns}/{kind}` | List(`?labelSelector=&service=&minRevision=&pageSize=&pageToken=`;每个 `labelSelector` 参数恰好一个 `key=value`,多个条件重复该参数,不按逗号拆分) |
| GET | `/v1/namespaces/{ns}/{kind}/{name}` | Get |
| PUT | `/v1/namespaces/{ns}/{kind}/{name}` | Put;`If-Match: <revision>`、`If-None-Match: *` |
| DELETE | `/v1/namespaces/{ns}/{kind}/{name}` | Delete;`If-Match` |
| GET | `/v1/namespaces/{ns}/configs/{name}/history` | History(`?limit=&pageToken=`) |
| POST | `/v1/namespaces/{ns}/configs/{name}:rollback` | `{ "toRevision": n }`,server 读历史后 Put;历史中没有该 revision 时返回 `INVALID_ARGUMENT`(`to_revision`,`OUT_OF_RANGE`) |
| GET | `/v1/namespaces/{ns}/watch?kind=&fromRevision=&fromEpoch=` | Watch,SSE,供 Dashboard 实时刷新;`kind` 取 `KIND_*` 枚举名,全局 kind 的 `{ns}` 为 `_system` |
| GET | `/v1/namespaces/{ns}/views/{services\|topology\|stats}` | Views;services、topology 带 `?pageSize=&pageToken=` |
| POST / DELETE | `/v1/serviceaccounts/{name}/tokens`、`…/tokens/{tokenId}` | 创建 / 吊销 token(§7.8);`If-Match` 为 ServiceAccount 的 revision |
| POST / GET | `/v1/namespaces/{ns}/configs:import` / `:export` | zip 批量导入导出(保留现有能力) |
| GET | `/v1/auth/config` | 登录页需要的公开参数,不需要登录(D34) |
| GET | `/v1/me` | 当前身份与有效权限 |

Put 的响应带 `ETag: "<revision>"`,`revision` 始终是对象自己的 revision:有变化时是新 revision;内容未变化(`changed = false`)时没有新 revision,
返回对象已有的 revision,`ETag` 照样带上,两者都可以直接用作下一次的 `expected_revision` / `If-Match`。Delete 的 `revision` 在 `deleted = true` 时是删除操作的 revision;
`deleted = false`(对象不存在)时是应答时 namespace 的 revision,对象在这个 revision 上不存在。两种响应的 `revision` 都可用作 `min_revision`。
Watch 的 SSE 流只承载一个 watch,权限变化时发出 `position_gone` 或 `canceled` 后结束,客户端重新连接。

**请求体大小**:普通请求体最多读 12 MiB,即最大资源(序列化 2 MiB,§4.6)在 JSON 中的上限:字符串的每个字节最多写成 6 个(`\u001f`,或为 HTML 转义的 `\u003c`);导入的 zip 最多 64 MiB。
`Content-Length` 超限时不读请求体,没有长度时读到上限即停止,都返回 400 `INVALID_ARGUMENT`(请求体承载的字段,`TOO_LONG`),与资源本身超过 `max-message-bytes` 时相同。
只限制字节数不够:JSON 的一个值最少只占两个字节,在内存中却要几十倍。所以普通请求体最多 200,000 个 JSON 记号(每个名称、每个值、对象和数组的两端各算一个),边读边数,超过即返回 `TOO_MANY`。
写操作(Put、rollback、导入、创建 token)先按路径中的 kind、namespace 和名称鉴权,再读请求体:没有权限的调用者得到 403,不会让 server 为它解析任何内容;Instance 按服务授权,服务只在请求体中,所以此时只检查有没有写权限。
导入的 zip 中,目录条目必须为空,否则返回 400:跳过它要先把它解压完。校验最多记录 1,000 项违规,错误中本来也只列出前几 KiB。

REST 请求严格解析,以下情况返回 400 `INVALID_ARGUMENT`(带违规字段)而不是悄悄接受:请求体中有消息没有的成员(否则拼错的 `lables` 会在 Put 时清空标签);
请求体的 `meta.namespace` / `meta.name` 不为空且与路径不同;`If-None-Match` 不是 `*`;`If-Match` 与 `If-None-Match` 同时出现。

token 端点的请求体和响应体是 proto 消息(`CreateTokenRequest` / `CreateTokenResponse` / `RevokeTokenResponse`):创建返回明文和 ServiceAccount 的新 revision;
吊销返回 200 和 `{revision, deleted}`,账号没有这个 token 时 `deleted = false`,`revision` 是账号未变的 revision,不算错误。

`{kind}` 取 `configs` / `instances`;全局对象走 `/v1/{namespaces|serviceaccounts|roles|rolebindings}/{name}`。
REST 与 gRPC 由同一 server 进程提供,JSON 编码使用 proto3 JSON 映射。
路径中的 `{name}` 是单个路径段:Config 名中的 `/` 必须编码为 `%2F`(WebFlux 的 `PathPattern` 按段匹配后再解码)。

**OpenAPI**(`api/` 构建产物 `cosky.yaml`)采用混合生成:`components.schemas` 由 proto 描述符按 proto3 JSON 映射自动生成,
保证与 proto 同步;`paths` 在 `api/src/main/openapi/paths.yaml` 中手写(本节路由无法从 RPC 自动推导:
`{kind}` 复数段、`If-Match` 头、SSE、`:rollback`、导入导出、token 端点);构建时合并并校验引用完整。token 端点的请求体与响应体
由 proto 生成 schema,和其他消息一样受 `buf breaking` 约束。

### 4.6 消息大小与分页(D23)

gRPC 默认单条消息上限 4 MiB,而一个 namespace 的全量可达 50 MB。所有可能变大的响应都按字节分开:
单条消息的资源总量不超过 `max-message-bytes`(默认 2 MiB)。单个资源最大约 1 MiB;写入时校验序列化后的资源不超过 `max-message-bytes`(没有单独上限的字段,如 scheme、Role 的规则,也由它约束),所以每条消息至少放得下一个。

| 响应 | 方式 | 一致性 |
|---|---|---|
| List | `page_size` + `page_token`;一页可能因字节上限少于 `page_size` | 见下 |
| Views: Services / Topology | `page_size` + `page_token`;`page_size = 0` 不限条数,只按字节分页,通常一页返回全部 | Services 同 List:每页报告第一页的 revision,token 携带 epoch;Topology 是软状态,每页重新读取,token 携带上一页最后一条边 |
| History | `page_token`;`limit` 仍是总条数 | 按 revision 倒序;token 携带游标(上一页最后一个 revision)和 `limit` 剩下的条数,翻页期间写入的新版本不占名额 |
| Watch `Snapshot` | `more = true` 表示还有分块,最后一块之前不发事件 | 所有分块来自同一个不可变快照 |
| Watch `Events` | `more = true` 表示同一 revision 还有事件,客户端收齐后原子应用 | 同一 revision |

- **List 的一致性**:server 无状态,不为翻页保留快照。token 携带 epoch、第一页的 revision 和游标(上一页最后一个 name)。
  每页读取当时的缓存,所以对象都不早于第一页的 revision。客户端从这个 revision 开始 Watch,只应用比对象 revision 更新的事件,即可收敛。
  需要一次拿到一致视图时用 Watch 的 `Snapshot`。
- **token 失效**:epoch 变化后 token 作废,返回 `INVALID_ARGUMENT`(字段 `page_token`),客户端从第一页重新 List。

---

## 5. 存储设计

### 5.0 Store SPI(`store/`,纯协程)

```kotlin
/** namespace 时间线上的位置;revision 只在同一 epoch 内可比较。 */
data class Position(val epoch: String, val revision: Long)

interface Store {
    /** 原子批写;全部未变化时返回当前 revision 且 changed = 0;一批内同一 key 只能出现一次。 */
    suspend fun apply(namespace: String, mutations: List<Mutation>, actor: String): ApplyResult

    /** 当前位置;namespace 不是 active 时为 null。 */
    suspend fun position(namespace: String): Position?
    fun readAll(namespace: String): Flow<Resource>                           // 全量加载,含完整只读元数据
    fun versions(namespace: String): Flow<ObjectVersion>                     // 只读 name → revision,用于反熵
    /** 有序、可续传;超出窗口抛 RevisionGoneException,`from` 不在当前时间线上抛 TimelineDivergedException;namespace 不再是 active 时结束。 */
    fun changes(namespace: String, from: Position): Flow<ChangeBatch>
    /** 日志中截至 `until` 的最新完整 revision,最多 `limit` 个事件,用于预填窗口(D29)。 */
    suspend fun recentChanges(namespace: String, until: Long, limit: Int): List<ChangeBatch>
    suspend fun history(key: ResourceKey, limit: Int): List<Resource>

    suspend fun grantLease(namespace: String, ttl: Duration, owner: String): GrantResult
    suspend fun leaseOwners(namespace: String, leases: Collection<Long>): Map<Long, String?>   // 用于校验所有者(§7.8);null = 已不存在
    suspend fun keepAlive(namespace: String, leases: Collection<Long>): Map<Long, LeaseRenewal?>   // 批量,TTL 由存储保存;null = 已不存在
    suspend fun expireLease(namespace: String, lease: Long, actor: String, force: Boolean): Boolean   // force = Revoke
    suspend fun expiredLeases(namespace: String, limit: Int): List<Long>     // 可以回收的:到期已超过 TTL/3(D32)
    suspend fun leaseStats(namespace: String): LeaseStats                    // 租约总数与已到期数,用于回收保护

    /** epoch 仍是 `expected` 时更换它,用于 `changes` 之外发现的不一致(§6.1);返回当前位置。 */
    suspend fun rotateEpoch(namespace: String, expected: String): Position

    /** 刷新拓扑边,保留 `retention`;软状态,不经过 revision(D30)。 */
    suspend fun recordTopology(namespace: String, edges: Collection<TopologyEdge>, retention: Duration)
    suspend fun topology(namespace: String): Set<TopologyEdge>               // 未过期的边

    /** state = active,新 epoch;已是 active 时不变;还有待清理的数据时先清理。 */
    suspend fun createNamespace(namespace: String): Position
    suspend fun namespaceState(namespace: String): NamespaceState?           // ACTIVE / TERMINATING / null
    /** 原子校验仍是 epoch 那一代、判空并置为 terminating;此后写入返回 NamespaceNotActive。epoch 不同返回 SUPERSEDED(§7.2,D43)。 */
    suspend fun terminateNamespace(namespace: String, epoch: String): TerminateResult
    /** 清理 epoch 那一代 terminating namespace 的全部数据(log、对象、历史、租约、拓扑,epoch 最后),只留 state、rev 与 lease:seq 墓碑;可重入,不碰重建的 namespace。 */
    suspend fun dropNamespace(namespace: String, epoch: String)

    /** 带过期的互斥锁,用于 Reaper 选主;owner 相同时为续约。 */
    suspend fun tryLock(name: String, owner: String, ttl: Duration): Boolean
    suspend fun unlock(name: String, owner: String)
}

/** 续期结果;`attached` 是挂在该租约上的实例数(D31)。 */
data class LeaseRenewal(val ttl: Duration, val attached: Int)

sealed interface ApplyResult {
    data class Applied(val revision: Long, val changed: Int) : ApplyResult
    data class Conflict(val index: Int, val currentRevision: Long?) : ApplyResult
    data class LeaseNotFound(val index: Int, val lease: Long) : ApplyResult
    data object NamespaceNotActive : ApplyResult
    data object BatchTooLarge : ApplyResult                                  // 超过操作数或总字节上限(§7.1)
}
```

用 sealed 结果表达业务失败,异常只用于基础设施故障;`changes` 是冷 `Flow`,取消收集即停止读取。
发现时间线分叉时由 Store 实现更换 epoch 并抛 `TimelineDivergedException`,调用方只需重新加载(§6.4)。

### 5.1 Redis 键布局(`store-redis/`)

所有键形如 `cosky:{<ns>}:…`,`{<ns>}` 是哈希标签,一个 namespace 的全部键落在同一 slot。全局对象使用 `ns = _system`。

| 键 | 类型 | 内容 |
|---|---|---|
| `cosky:{ns}:state` | String | `active` / `terminating`;写入前必须是 `active`(§7.2) |
| `cosky:{ns}:epoch` | String | 时间线标识,128 位随机值;`createNamespace` 创建,分叉时比较并更换 |
| `cosky:{ns}:rev` | String | namespace revision,INCR 递增;删除 namespace 时保留,重建后接着递增(§7.2) |
| `cosky:{ns}:obj:<kind>` | Hash | name → 资源 protobuf 字节(确定性序列化,meta 中只读字段除外) |
| `cosky:{ns}:ver:<kind>` | Hash | name → 元数据 `<revision>:<create_revision>:<created_ms>:<updated_ms>:<actor>` |
| `cosky:{ns}:log` | Stream | 变更日志;ID = `<revision>-<seq>`;字段 `t`(P/D)、`k`(kind)、`n`(name)、`m`(元数据)、`o`(对象字节);由脚本裁剪,默认最多 10,000 条、64 MB(D38) |
| `cosky:{ns}:log:bytes` | String | 日志当前的字节数,与日志在同一个脚本内更新(D38) |
| `cosky:{ns}:hist:config:<name>` | Sorted Set | score = revision,member = `<元数据>\0<对象字节>`;保留最近 20 个 |
| `cosky:{ns}:hist:idx` | Set | 有历史的 Config name,`dropNamespace` 据此枚举,不需要 SCAN |
| `cosky:{ns}:lease` | Sorted Set | lease id → 到期时间(ms,Redis `TIME`) |
| `cosky:{ns}:lease:ttl` | Hash | lease id → TTL(ms),续期时据此计算新的到期时间 |
| `cosky:{ns}:lease:owner` | Hash | lease id → 授予它的主体(§7.8) |
| `cosky:{ns}:lease:attach` | Sorted Set | member = Instance name,score = lease id |
| `cosky:{ns}:lease:seq` | String | 租约 id 的序号;id = 秒级时间 × 2^20 + 序号,序号丢失后也不会重复客户端还持有的 id;小于 2^53,作为 score 不丢精度;删除 namespace 时与 `rev` 一起保留,同一秒内重建也不会发出旧 namespace 的租约 id(§7.2) |
| `cosky:{ns}:topology` | Sorted Set | member = `<consumer>\0<producer>`,score = 到期时间(ms,Redis `TIME`);软状态(D30) |
| `cosky:lock:reaper` | String | 回收 Leader 锁,`SET NX PX` |

另有 Pub/Sub 频道 `cosky:hint`,只用作追尾的唤醒提示(§6.1)。

设计要点:
- **元数据与对象分开存**:Lua 无法改写 protobuf,所以把只读元数据放进 `ver:<kind>`,
  server 读取时把两者组装成完整 `Resource`。CAS 只需比较其中的 revision。
- **事件和历史带元数据**:Stream 的 `m` 字段与历史成员都包含元数据,不回读也能还原完整 `Resource`,
  `updated_by` + Config 历史的审计链(D12)才成立。`actor` 放在最后,可以包含 `:`,不允许包含控制字符。
- **历史成员唯一**:成员包含 revision,内容相同的版本不会互相覆盖,A → B → A 保留三条。
- **实例挂载集中存**:`ZADD lease:attach` 天然把实例从旧租约迁到新租约,一个实例不可能同时挂两个租约。
  脚本不需要知道旧租约,也不需要动态键;Lua 读不了 protobuf 中的 `lease`,由 server 传入又可能已过期。
- **无变化判断**:`obj` 的字节由确定性序列化产生(map 按 key 排序),否则 labels / metadata 顺序不同就会产生新 revision。
  内存实现按消息语义比较,行为相同。
- **Stream ID 即 revision**:`XRANGE log <rev+1>-0 +` 就是"从 revision 续传";一次原子批写共享同一 revision,用 `seq` 区分。
- 时钟统一使用 Redis `TIME`,server 副本之间不依赖本机时钟。
- **连接**:Linux 上设置 `TCP_USER_TIMEOUT`(30 秒)。Redis 主机静默消失时没有 RST,有命令在途时 keepalive 也不起作用,否则连接要重传很多分钟才断开。这要求 epoll,所以 server 同时带 x86 和 arm64 的 Netty 原生库。

### 5.2 脚本(所有键都在 `KEYS` 中显式声明)

| 脚本 | 作用 |
|---|---|
| `apply.lua` | 通用原子批写:校验 `state = active` → 逐项校验 CAS 与租约 → 内容不变的项跳过 → 若有变化则 `INCR rev` → `HSET/HDEL obj/ver` → 维护 `lease:attach` → Config 写历史并 `SADD hist:idx` → `XADD log`(每项一条)并裁剪(D38)→ `PUBLISH cosky:hint` → 返回新 revision 或冲突明细 |
| `lease_grant.lua` | 校验 `state = active` → 生成 id,`ZADD lease <TIME+ttl> id`,`HSET lease:ttl id ttl`,`HSET lease:owner id owner` |
| `lease_keepalive.lua` | 批量:读 `lease:ttl`,存在则 `ZADD lease <TIME+ttl> id` 并用 `ZCOUNT lease:attach id id` 返回挂载实例数(D31),不存在返回 0;已到期但未回收的租约同样续期(到期只表示可以回收);**不改 revision、不写日志** |
| `lease_expire.lua` | 对单个租约:确认 `score ≤ TIME` → `ZRANGEBYSCORE lease:attach id id` 取挂载实例 → 有实例则等价于一次 apply 删除它们 → 清理 `lease:attach`、`lease:ttl`、`lease:owner`、`lease`。Revoke 复用此脚本(跳过到期检查);`actor` 到期回收时为 `system`,Revoke 时为调用者 |
| `tail.lua` | 一次原子读:比较 epoch → 比较 `rev` 与已应用 revision → 比较已应用 revision 的日志条目 → 返回后续事件(§6.1、§6.4) |
| `read_batch.lua` | 全量读取的一批:`HSCAN ver` 后在同一脚本内 `HGET obj`,对象与元数据总是匹配,也避免大 Hash 的 `HGETALL` 阻塞 Redis |
| `epoch_rotate.lua` | 比较并更换 epoch,多个副本同时发现分叉时只有一个生效;只更换 `active` namespace 的,正在删除的 namespace 保持 epoch,删除按它清理(D43) |
| `namespace_remove.lua` | 删除一批 namespace 数据;namespace 已被其他副本重新创建时什么也不做 |
| `lease_query.lua` | 用 Redis `TIME` 统计租约总数与到期数,并列出可以回收的租约,即到期已超过 TTL 三分之一的(D32) |
| `lock_acquire.lua` / `lock_release.lua` | `tryLock` / `unlock`:比较 owner 后续约或释放 |
| `topology_record.lua` | 校验 `state = active` → `ZADD topology <TIME+retention> edge` → `ZREMRANGEBYSCORE` 清理已到期的边;**不改 revision、不写日志** |
| `topology_read.lua` | 用 Redis `TIME` 读取未到期的边 |
| `namespace_create.lua` | 已是 `active` 时返回当前位置;否则 `SET state active`,写入新 epoch |
| `namespace_terminate.lua` | `state = active` 而 `epoch` 不是删除开始时的值,返回 `SUPERSEDED`;`HLEN obj:config` 与 `HLEN obj:instance` 都为 0 时 `SET state terminating`,否则返回不为空 |

`dropNamespace` 不是单个脚本:先读 `hist:idx` 和 `lease`,再分批 `UNLINK` 各键,只留 `state`、`rev` 和 `lease:seq`。租约的键最先删除,每个租约先删 TTL:续期和到期不看 `state`,只看这些键,否则会把前一批删掉的 `lease` 或日志写回来。每一批都在 `namespace_remove.lua` 内校验 `state` 不是 `active`、`epoch` 仍是删除针对的值,`epoch` 最后删除,所以任何一步中断都可以按同一 epoch 重新执行,而重建的 namespace 不会被清理(D43)。

`apply.lua` 伪代码:

```lua
-- KEYS: state, rev, log, lease, lease:attach, hist:idx, 然后每个 op: obj, ver, hist(仅 Config)
-- ARGV: namespace, actor, n_ops, 然后每个 op: type, kind, name, expected_rev, bytes, lease;now 由脚本内 TIME 取得
if GET state ~= "active" then return {"NAMESPACE_NOT_ACTIVE"} end
local changed = {}
for each op do
  local cur = parse(HGET ver name)                  -- {rev, create_rev, created_ms, ...} 或 nil
  check expected_rev against cur.rev                -- 失败 → return {"CONFLICT", index, cur.rev}
  if op.lease ~= 0 and not ZSCORE(lease, op.lease) > now then return {"LEASE_NOT_FOUND", index} end
  if op.type == PUT and HGET(obj, name) == op.bytes then skip end     -- 无变化
  if op.type == DELETE and cur == nil then skip end                   -- 无变化
  table.insert(changed, op)
end
if #changed == 0 then return {"OK", GET rev, 0} end
local rev = INCR rev
for i, op in ipairs(changed) do
  local m = rev..":"..(cur.create_rev or rev)..":"..(cur.created_ms or now)..":"..now..":"..actor
  if PUT:    o = op.bytes; HSET obj name o; HSET ver name m
             if op.lease ~= 0 then ZADD lease:attach op.lease name else ZREM lease:attach name end
             Config 时 ZADD hist rev (m.."\0"..o) + ZREMRANGEBYRANK 截断 + SADD hist:idx name
  if DELETE: o = HGET obj name; HDEL obj/ver name; ZREM lease:attach name
  XADD log (rev.."-"..(i-1)) t P|D k kind n name m m o o; INCRBY log:bytes <字节数>
end
PUBLISH cosky:hint namespace                        -- 只是提示,丢失由轮询兜底
return {"OK", rev, #changed}
```

DELETE 的 `m` 描述删除操作本身(revision、时间、操作者),`o` 是删除前的对象。

`tail.lua` 伪代码(`applied_m` 是已应用 revision 首条日志的 `m`):

```lua
-- KEYS: epoch, rev, log
-- ARGV: known_epoch, applied, applied_m, count
if GET epoch ~= known_epoch then return {"EPOCH", GET epoch} end
if (GET rev or 0) < applied then return {"DIVERGED"} end            -- 回退,尚未涨回
if applied > 0 then
  local e = XRANGE log applied-0 applied-0
  if #e == 0 then return {"GONE"} end                               -- 落后超出窗口
  if e.m ~= applied_m then return {"DIVERGED"} end                  -- 回退后已涨回,同一 revision 内容不同
end
return {"OK", GET rev, XRANGE log (applied+1)-0 + COUNT count}      -- COUNT 截断时调用方丢弃末尾不完整的 revision
```

### 5.3 持久性与 Redis 部署建议

- 必须开启 AOF(`appendfsync everysec`);主从切换存在丢失最后约 1 秒写入的风险,在文档中明示。
- 支持 Standalone / Sentinel / Cluster;Cluster 下按 namespace 自然分布到各分片,任何命令都不跨 namespace(§6.1)。
- server 检测时间线分叉(§6.4),发现后更换 epoch 并让所有 watcher 重新 List,避免客户端停留在已被丢弃的视图上。
- **启动检查(D31)**:server 连接后读取 `INFO`(Cluster 下检查每个 master):`maxmemory_policy` 不是 `noeviction`,或版本低于 7.0 时拒绝启动;`INFO` 被限制而读不到时只记 WARN。托管 Redis 的默认策略常是 `volatile-lru`,需要先改参数组。CI 矩阵覆盖 Redis 7.0、7.4、8.12 和 Valkey 8。
- **不使用 `WAIT`(D31)**:建议配置 `min-replicas-to-write 1` 和 `min-replicas-max-lag 10` 缩小丢写窗口。残余风险:主从切换时,已确认的 Config 写入和 token 吊销仍可能回滚,只能通过 ERROR 日志和 `cosky_revision_regression_total` 发现。

---

## 6. 核心流程

### 6.1 Watch Cache(server 内)

```
启动 / 新 namespace:
  E0 = GET epoch(由 createNamespace 创建)
  R0 = GET rev
  分批 read_batch.lua                     -- HSCAN ver + HGET obj,每个对象与其元数据原子读出;可能比 R0 新
  XRANGE log - +                          -- 预填窗口(D29);比对象 revision 更新的事件同时回放
  进入追尾:收到提示或轮询到期时执行 tail.lua

内存结构(每 namespace):
  objects: kind → name → Resource
  window:  最近的 revision,最多 N 个事件和 window-bytes 字节,与日志的上限相同(D36、D38),整批淘汰,最新的 revision 总是保留
  epoch:   当前时间线
  revision: 已应用的最大 revision
```

- 所有 Get/List/Watch 由 Watch Cache 服务,只有写操作打到 Redis。
- `min_revision`:缓存 revision 未达到时挂起等待(默认最多 3 秒),实现跨副本的"读己之写"。
- 客户端 `from_epoch` 不一致或 `from_revision` 早于窗口 → 返回 `position_gone`(`EPOCH` / `COMPACTED`),客户端重新 List 后从新位置 Watch。
- `from_revision` 大于副本 revision(D29):副本落后于客户端,位置仍然有效。该 watch 挂起等副本追上,不影响同一条流上的其他 watch;其间 epoch 变化则发 `position_gone`(`EPOCH`)。超过 `read.min-revision-timeout` 后读一次 Store:Store 有这个位置,说明只是本副本落后,以 `UNAVAILABLE`(`REPLICA_NOT_READY`)结束整条流,客户端换端点重连;Store 也没有,说明这个位置来自无人发现的被丢弃时间线(§6.4 的残余风险),发 `position_gone`(`REGRESSION`),否则客户端会一直重连。
- `from_revision = 0` 的 watch 等副本首次加载完成,加载多久都等;但本副本加载失败(如连不上 Store)时以 `UNAVAILABLE`(`REPLICA_NOT_READY`)结束整条流,客户端换端点,而不是停在一个只发 `progress` 的副本上(#1264)。带位置的 watch 同样不再等满超时。
- 读请求遇到本副本尚未加载完的 namespace 同样返回 `REPLICA_NOT_READY`,鉴权遇到尚未加载完的 `_system` 也是(namespace 为 `_system`)。
- 重新加载期间 watcher 只是等待,不会被结束。新视图的 epoch 不变且位置仍在窗口内就继续,所以一次 Store 读取失败不会让所有客户端重新 List。namespace 不再是 active 时,watcher 收到 `canceled`(`NAMESPACE_NOT_FOUND`)。
- 裁剪可能截断最旧 revision 的批次,这个 revision 就不完整,不能从它之前续传。可续传下限由最旧条目决定:序号为 0 时是该 revision 减 1,否则是该 revision 本身。
- 空闲 watcher 每 10 秒收到一次 `progress`,保证其记录的 revision 持续前进,重连时不易落出窗口。从某个位置续传的 watch 追上后立即收到一次 `progress`,客户端据此知道手里的快照已是最新(§7.5)。

**追尾(D21)**:不使用 `XREAD`。Cluster 下跨 slot 的多键 `XREAD` 直接报 `CROSSSLOT`,每 namespace 一条阻塞连接又会让连接数随 namespace 增长。

- **提示**:写脚本最后执行 `PUBLISH cosky:hint <ns>`,每个 server 副本只持有一条订阅连接。普通 Pub/Sub 在 Cluster 中广播到所有节点,
  订阅任一节点即可,三种部署方式行为一致。提示丢失只影响延迟,不影响正确性。
- **读取**:`NamespaceCache` 收到提示(连续提示合并)或距上次读取超过 `tail-poll-interval`(默认 1 秒)时执行 `tail.lua`;
  订阅连接重建后立即读取全部 namespace。所有命令都不阻塞,可以共用一条复用连接。
- **负载**:兜底轮询约为 副本数 × namespace 数 ÷ 间隔 次/秒。单节点 Redis 7.4 容器实测空轮询约 15 万次/秒,namespace 很多时可调大间隔。

`tail.lua` 一次原子读取返回以下结果之一:

| 结果 | 含义 | 处理 |
|---|---|---|
| `OK` | 时间线连续 | 应用后续事件 |
| `EPOCH` | 其他副本已更换 epoch,或 epoch 已丢失 | 重新加载,向 watcher 发送 `gone` |
| `DIVERGED` | 本副本发现时间线分叉 | 按 §6.4 处理 |
| `GONE` | 落后超出 Stream 窗口 | 重新加载,落在新窗口之外的 watcher 收到 `gone` |

**反熵(D19)**:增量路径上的任何缺陷都不应永久生效。server 每 `anti-entropy-interval`(默认 5 分钟)扫描 `ver`,与缓存比较 name → revision,
扫描期间有变更的 name 跳过,其余不一致时更换 epoch,所有副本和 watcher 随之重新加载(§6.4)。客户端的低频重建见 §7.5。

### 6.2 租约与实例生命周期

```
client                         server                         Redis
  │ Grant(ns, ttl=30) ───────▶ │ lease_grant.lua ───────────▶ │
  │ Put Instance{lease=L} ───▶ │ apply.lua ─────────────────▶ │  PUT 事件
  │ KeepAlive(L) 每 10s ─────▶ │ lease_keepalive.lua(批量)─▶ │  无事件
  │                            │                              │
  │ 进程正常退出:Revoke(L) ──▶ │ lease_expire.lua ──────────▶ │  DELETE 事件
  │                            │                              │
  │ 进程崩溃,租约到期           │ Reaper Leader 每 1s:          │
  │                            │  到期超过 TTL/3 的租约(D32)  │
  │                            │  逐个 lease_expire.lua ─────▶ │  DELETE 事件
```

- KeepAlive 返回 `ttl_seconds = 0`(租约已过期被回收)时,客户端重新 Grant 并重新注册其全部实例。回收已删除这些实例,管理员对它们的修改(如 `weight = 0` 摘流、metadata)随之消失,重新注册用的是应用自己的值:客户端不跟踪服务端的管理修改,服务端也不另存覆盖值(#1093)。要在重启和租约丢失后仍保持摘流,应修改应用自己的注册权重(starter 的 `cosky.registry.weight`)。
- KeepAlive 响应带 `attached_count`,即挂在该租约上的实例数(D31)。主从切换可能丢失最近的 Put,而更早的租约还在,续期一直成功。客户端发现它少于本地注册数时以 `expected_revision = -1` 重新创建本地注册,不重新 Grant:只有缺失的实例被创建,仍在的保持原样,包括管理员之后的修改,所以并发注册造成的误判也无害。
  这也意味着手工删除存活进程的 Instance 会被恢复:要摘除仍在运行的实例,把 `weight` 设为 0。
- 存储不可用时 KeepAlive 流以 `UNAVAILABLE` 结束,**不代表租约丢失**:客户端保留注册信息,重连成功后立即续期,不等下一周期。
- 一个进程在一个 namespace 只持有一个租约,心跳成本 O(进程数),与实例数无关。
- 持久实例 = 不挂租约的 Instance,无特殊分支。
- Reaper 由 `cosky:lock:reaper` 锁选主(PX 15s,每 5s 续约);Leader 失效最多延迟一个锁周期加一个恢复宽限,只影响回收时效,不影响正确性。
  副本停止时,Reaper 作为 bean 先于 store 关闭:Leader 停止回收后释放锁(最多等存储 1 秒,超时则任其过期),其他副本下一轮即可接手,不必等满锁周期。

**回收保护(D20)**:控制面故障超过 TTL 后恢复时,到期的主要是仍然存活的进程。如果立即回收,所有实例都会被删除,
消费者读到空列表,客户端再集中重新注册。Reaper 每轮依次判断:

1. **恢复宽限**:成为 Leader 或访问存储失败后,`reaper-grace`(默认 30 秒)内不回收。这段时间足够客户端走完最长 10 秒的重连退避并立即续期;
   到期但未回收的租约仍可续期,所以存活进程不需要重新注册。存储挂起而不报错时同样算访问失败:两轮之间,或一轮中途的一次访问,超过 5 个 `reaper-interval` 就重新开始宽限。
   访问只在某个 namespace 失败时(如 Redis Cluster 的一个分片不可用),只有它进入自己的宽限,其他 namespace 照常回收,Reaper 也保持 Leader:它的进程同样无法续期,而别的分片上的不受影响。宽限期间每轮仍读一次它的租约统计,所以宽限从最后一次失败算起。连续失败只在第一次记 WARN,每次计入 `cosky_reaper_failures_total{namespace}`;reconciler 同样逐个 namespace 隔离失败,它失败也不妨碍回收。
   获取锁或读取 namespace 列表失败,以及任何一次超过门槛的访问,包括超时后才报错的,仍让所有 namespace 重新开始宽限:回收器分不清挂起的是一个分片还是整个 store。Redis store 的命令超时(5 秒)与默认门槛相当,所以到不了的节点上的命令要立即失败,失败才局限于它的 namespace,写入也立即得到 `UNAVAILABLE` 由调用方重试。Lettuce 默认把连接断开期间的命令留在缓冲区等它恢复,直到超时:
   - 单机与 Sentinel 下连接断开期间命令立即失败(`REJECT_COMMANDS`),断开时正在途中的命令也随之失败,不在重连后重发(它可能已经执行过)。提示订阅因此在 store 创建时就完成:断开期间的订阅请求同样立即失败,而 Lettuce 重连后只恢复 Redis 确认过的订阅。
   - Cluster 下不用 `REJECT_COMMANDS`:Lettuce 会连正在建立的节点连接上的命令一起拒绝,包括计划内故障切换时 MOVED 重定向到刚提升的副本的命令。store 在发出命令前自己检查:命令所在槽位的节点连接已建立而处于断开状态时立即失败,正在建立的连接照旧等待。断开那一刻正在途中的命令仍等到超时。
   - Cluster 下集群判定下线(`fail`)的节点不参与路由和拓扑读取,它的槽位在副本接管或它恢复之前没有节点,命令立即失败;只是一个节点怀疑(`fail?`)不算。

   仍要等满超时的,只有挂起而连接未断的节点(进程卡住、主机消失)在集群判定它下线之前,即 `cluster-node-timeout`(默认 15 秒)再加一次拓扑读取:这期间所有 namespace 一起宽限,之后只有它的 namespace 等待。
2. **大比例到期暂停**:按 namespace 读取 `leaseStats`。租约数不少于 `protection-min-leases`(默认 10)且到期比例超过 `protection-threshold`(默认 50%)时暂停回收,
   记录 ERROR 日志并置位 `cosky_lease_protection_active`。这一层覆盖宽限检测不到的情况,例如客户端与 server 之间分区、Reaper 到 Redis 却正常。
   比例回落后重新开始恢复宽限,因为客户端是陆续回来的:比例跌破门槛时,还有很多正在重连。持续超过 `protection-max-duration`(默认 5 分钟)后不再暂停,避免死实例一直留存。
3. **单轮上限**:每个 namespace 每轮最多回收 `reaper-max-per-tick`(默认 100)个租约,让删除事件平滑扩散。

**回收时机(D32)**:租约到期后再等 TTL 的三分之一才回收。客户端每 TTL/3 续期一次,所以同一次分区切断的租约是在 TTL/3 内陆续到期的,不是同时到期。
如果到期即回收,到期的租约总是刚出现就被删掉,比例永远到不了 `protection-threshold`,整个 namespace 的实例都会被逐个删除。等过这一段,切断的租约都已到期,第 2 层才能在删除任何实例之前做出判断。
同一 namespace 混用差别很大的 TTL 时,这个判断会变弱:短 TTL 的租约可能先于长 TTL 的进入回收,比例因此被低估。

代价是死实例在 TTL 的 4/3 后才被摘除(默认 40 秒),真实的大面积崩溃时最多再多保留 `protection-max-duration`,调用方要靠重试和熔断应对。正常退出走 Revoke,不受影响,也不计入到期比例。

### 6.3 认证与授权

- **ServiceAccount**:token 为 32 字节随机数,格式 `cosky_<id>_<secret>`;server 只存 SHA-256,
  校验时查 Watch Cache(`_system` namespace),不访问 Redis。gRPC metadata / HTTP 头均为 `Authorization: Bearer`。
- **人员**:配置 OIDC 时,Dashboard 走授权码 + PKCE,server 用 JWKS 校验 ID Token,
  `sub` → `USER`、`groups` claim → `GROUP`。未配置 OIDC 时,Dashboard 使用 ServiceAccount token 登录。
- **Bootstrap**:首次启动若 `_system` 中无任何 RoleBinding,读取环境变量 `COSKY_BOOTSTRAP_TOKEN`
  创建 `admin` ServiceAccount 并绑定内置 `admin` 角色(`namespaces = ["*"]`)。
  - secret 至少 22 个 base62 字符(约 128 位,D47)。开启鉴权时每次启动都校验格式和长度,用不用得到都校验,不合格以 StartupFailure 拒绝启动,消息不含 token。
  - 已有 RoleBinding 时不读取它,所以换一个值找不回丢失的管理员 token:要靠另一个管理员(绑定 `admin` 的 OIDC 组,或离线保存的另一个管理员 token),最后手段是在别人访问不到的地方临时运行一个关闭鉴权的 server。
  - store 丢失全部数据时 reconciler 按它重建管理员(§7.2),所以吊销 bootstrap token 后,环境中(如 k8s Secret)应换成一个未用过的新 token 作为应急凭据,或者删除;保留已吊销的旧值,数据丢失后它会重新成为管理员。
- **内置角色**:`admin`(全部)、`viewer`(GET/WATCH 全部)、`client`(Config GET/WATCH,Instance 全部)、`service`(同 `client`,但只能写 `spec.service` 与主体同名的 Instance)。Role 不能使用这些名称,否则写入成功却被内置角色覆盖。
  内置角色的规则对所有 namespace 生效,由 RoleBinding 的 `namespaces` 限定范围;按服务隔离时给服务建同名 ServiceAccount 并绑定 `service`,更细的范围用自定义 Role(§7.8)。
- **Namespace 默认账号(D45)**:`cosky.auth.namespace-accounts`(默认 `true`)开启时,每个 namespace 都有一个同名 ServiceAccount 和同名 RoleBinding(内置 `client`,`namespaces` 只含这个 namespace),同一个环境的应用共用它的 token 即可接入。
  - 两者带标签 `cosky.namespace`(namespace 名)和 `cosky.generation`(Namespace 对象的 `create_revision`)。带这两个标签的 RoleBinding 只在同名 Namespace 对象存在、且其 `create_revision` 等于 `generation` 时生效:删除后重建的 namespace 是新的一代,旧 token 不能访问它,也不依赖清理及时。
  - 创建 Namespace 对象后立即写入两者(`MUST_NOT_EXIST`);reconciler 补建缺失的、替换代际不符的,并删除 Namespace 对象已不存在的,所以升级前已有的 namespace 也会有。删除 namespace 时一并删除。
  - ServiceAccount 和 RoleBinding 上的这两个标签由 server 维护,与 token 一样:Put 保留已有的值,忽略请求中的。否则能写 ServiceAccount 的账号可以把自己持有 token 的账号冒充为默认账号,由 server 给它绑定权限(D46)。
  - 已有同名但没有这两个标签的 ServiceAccount 或 RoleBinding 时,server 不动它们,记 WARN,这个 namespace 没有默认账号。`_system` 没有默认账号。
  - token 与其他 ServiceAccount 一样由 token 端点创建、轮换和吊销(§7.8)。关闭开关后不再创建和清理,已有的照常生效,需要时手工删除。
  - Bootstrap 判断"是否已有 RoleBinding"时不计带这两个标签的绑定,否则 `default` 的默认绑定会让管理员永远建不出来。
- **审计**:每个 revision 的 `updated_by` + Config 历史即变更追溯;每次写入和认证事件另输出一行结构化审计日志(§7.8),
  由运维的日志系统收集,server 不存储审计数据。
- **拓扑视图(D30)**:server 记录"consumer × Watch 的服务",即 consumer → producer 边,无需客户端额外写入。只记录按 service 过滤的 Instance watch:watch 整个 namespace 不代表依赖全部服务。
  consumer 优先取 gRPC metadata `cosky-client-name`(starter 填 `spring.application.name`;只是标签,不参与鉴权),其次取已认证主体,都没有时不记录。
  每个副本每 `view.topology-flush-interval` 把当前 watcher 的边写入 `topology`,保留 3 倍间隔;`Topology` 直接读 Store。

### 6.4 时间线分叉检测(D19)

Redis 主从切换或重启可能丢失最后约 1 秒的写入。此后 `rev` 先回退,新写入又复用这些 revision,内容却不同。
只比较数字发现不了这种情况:从已应用 revision 往后读,读不到也不会报错;revision 一旦涨回原值,客户端的 `from_revision` 又显得合法。

所以 revision 只在同一 **epoch** 内可比较。`tail.lua` 每次读取时在同一原子操作里检查:

- `rev` 小于已应用 revision:发生了回退,尚未涨回;
- 已应用 revision 的日志条目与记录的 `m` 不同:回退后已经涨回。`m` 包含写入时间,不同时间线上几乎不可能相同。

读取失败不结束跟随:故障切换通常先表现为读取失败,跟随方保留已应用的位置并重试,切换完成后上面两条检查才有依据。
其他原因导致重新加载时,如果同一 epoch 下的 `rev` 比已应用的小,同样算分叉。

任一成立即为分叉,发现分叉的 server:

1. 将该 namespace 标记为 `diverged`,暂停服务读请求(返回 `UNAVAILABLE`,原因 `REVISION_REGRESSION`);
2. 用 `epoch_rotate.lua` 比较并更换 epoch,多个副本同时发现时只有一个生效;
3. 重新执行启动流程加载全量;
4. 向该 namespace 所有 watcher 发送 `gone`,客户端重新 List;
5. 记录 ERROR 日志与指标 `cosky_revision_regression_total`。

Redis 可能暂时拒绝更换 epoch:按 §5.3 设置了 `min-replicas-to-write` 时,刚提升的主节点还没有副本,只读的 `tail.lua` 照常应答,写入一律被拒绝。
此时不执行第 1 步:保留最后的视图继续服务读请求和 watcher,每个轮询间隔重试,直到换掉 epoch。这期间谁也写不进去,旧视图与 Redis 的差别只有丢失的那几次写入,
从它得到的位置在更换后都会收到 `gone`;而没有视图会让所有副本同时退出就绪,`_system` 分叉时还会让所有请求无法鉴权。
重试时不能忘记分叉:跟随方保留已应用的位置和 `m`,写入恢复后 revision 即使先涨回原值,下一次读取仍会发现分叉。

其他副本下次读取时得到 `EPOCH`,执行第 1、3、4 步。离线客户端重连时带旧 `from_epoch`,同样收到 `gone`。
`_system` 适用同样的规则,token 与权限缓存随重新加载重建。

残余风险:

- 分叉发生后、epoch 更换前(通常不超过一个轮询间隔)连上的 watcher 可能按旧 epoch 续传;epoch 更换后它们也会收到 `gone`,视图自愈。
- 所有 server 副本与 Redis 同时重启时,没有副本记得旧位置,发现不了分叉;客户端若带旧 epoch 且 revision 已涨回,由客户端低频重建兜底(§7.5)。
- `expected_revision` 与 `min_revision` 不带 epoch,切换后的短窗口内可能匹配到被复用的 revision,接受此风险。

### 6.5 客户端

```kotlin
// CoSkyClient 持有一个 CoroutineScope(SupervisorJob),close() 时取消全部 Watch 与保活
val cosky = CoSkyClient(CoSkyClientOptions(listOf("cosky:9090")) { token = System.getenv("COSKY_TOKEN") })
val ns = cosky.namespace("prod")

val config: StateFlow<Resource?> = ns.configs.watch("order-service.yaml")          // 热流,多处订阅共享一个 Watch
val current = config.first { it != null }                                         // suspend 等待首个值
val registration = ns.instances.register(service = "order", endpoint = endpoint { scheme = "http"; this.host = host; port = 8080 })  // suspend
val payment: StateFlow<List<Resource>> = ns.instances.watch(service = "payment")
val target = ns.loadBalancer("payment").choose()                                  // 非 suspend:只读本地快照
registration.close()                                                              // suspend:删除实例,最后一个实例连同租约一起撤销
```

- 同一 key 的多个 `watch` 调用共享一个底层 Watch,它存活到 client 关闭。热路径只读 `StateFlow.value`,不算订阅,所以订阅数无法判断何时可以取消;一个进程关心的 key 也是有限的。例外是 starter 的导入(§7.7),它随刷新增减:导入通过内部的 `configs.hold` 持有 Watch,最后一个持有者关闭、且没有 `watch`/`load` 用过这个 key 时,向 server 发 Cancel 结束它,不再占用单条流的配额(#1235)。
- 热路径(`choose()`、`config.value`)只读 `StateFlow.value`,不挂起、不分配。
- 一条 gRPC 连接承载全部 Watch 与 KeepAlive;重连新建连接,多个 server 端点时轮换,只有一个端点(如 Kubernetes Service)时新建到它的连接(§7.5),重连带 `from_revision` 和 `from_epoch`。
- 快照落盘(§7.5):有快照时启动先加载,立即可用,连接成功后从快照位置续传。
- 负载均衡:一个 `LoadBalancer` SPI,内置加权随机(前缀和 + 二分)与轮询。

---

## 7. 详细设计

### 7.1 资源语义

- **Put 是整体替换**,不支持局部 patch。请求中的只读字段(`revision`、`create_revision`、时间、`updated_by`、`sha256`)被忽略,由 server 填写。
- **创建 / 更新**由 `expected_revision` 区分:`-1` 仅创建,`>0` CAS 更新,`0` 不校验(upsert)。
- **无变化写入**:内容(确定性序列化后的对象字节)与当前一致时返回 `changed = false`,不推进 revision,不产生事件。
- **删除后重建**:`create_revision` 重新开始;Config 历史在删除后**保留**到 Config 被重建或 namespace 被删除,可通过 rollback 从历史恢复(恢复即重建)。8.0 不做 TTL,历史量受"出现过的 name 数 × `history-size`"限制。
- **Instance 的服务不可变(D35)**:Put 不能改变已有 Instance 的 `spec.service`,否则返回 `INVALID_ARGUMENT`;要换服务,先删除再创建。校验读副本的视图,有 `expected_revision` 时读到该 revision;不带 `expected_revision` 的写入在副本落后的瞬间可能漏过,后果是旧服务的 watcher 到下一次低频重建才发现实例已离开。
- **Instance 与租约**:租约必须属于同一 namespace,且在写入时未到期;允许把实例从一个租约迁到另一个,或改为不挂租约,旧租约随后到期不影响该实例。
- **labels 选择器**:仅支持等值匹配,多个条件为 AND。

| 限制 | 默认值 |
|---|---|
| Config 内容 | ≤ 1 MiB |
| Instance metadata | ≤ 64 项;key ≤ 63 字符,value ≤ 1024 字符 |
| labels | ≤ 32 项;key ≤ 63,value ≤ 253;key 字符集见 §4.2 |
| description | ≤ 1024 字符 |
| History `limit` | 0 或超过 `history-size` 时按 `history-size` 截断,负数非法 |
| 一次批写(apply)的操作数 | ≤ 100 |
| 一次批写(apply)的总字节 | ≤ 8 MiB |
| 单条消息的资源总量 | ≤ 2 MiB(§4.6) |
| List `page_size` | 0 = 默认 500,最大 1000 |
| `Rule.names` | ≤ 64 项 |
| 单 namespace 对象数 | 软上限 100,000(超过告警,不拒绝) |
| Config 历史 | 每个 Config 最近 20 个 revision |

### 7.2 Namespace 生命周期

- `_system` 在 server 首次启动时自动创建;`default` namespace 在 bootstrap 时创建。
- **创建**:先 Put `_system` 中的 Namespace 对象,再 `Store.createNamespace`(`state = active`,新 epoch),所以被拒的 Put 不留下 reconciler 找不到的 namespace(#1241);中途停下的创建由 reconciler 补完。完成创建的这一步可能迟到:对象此后已被删除,或对象上的删除标记记的是更早的一代,说明它重建的 namespace 无人认领,而 reconciler 只按对象巡检,发现不了。所以 `createNamespace` 之后再按最新写入读一次对象,迟到时按自己得到的 epoch 终止并清理这一代;清理后若有并发的创建写下了未标记的对象(它可能把这一代当成了自己的),再创建一次。创建请求与 reconciler 都走这一步(#1262)。
- **写入(D25)**:`apply.lua`、`lease_grant.lua` 要求 `state = active`,否则返回 `NOT_FOUND`(detail `NAMESPACE_NOT_FOUND`)。判断在脚本内完成,不依赖缓存,所以迟到的写入不会让已删除的 namespace 复活。
- **只允许删除空 namespace**(无 Config、无 Instance),否则返回 `FAILED_PRECONDITION` / HTTP 409(`NAMESPACE_NOT_EMPTY`),防止误删整片数据。删除先标记,再分三步,每步都可重入:
  0. **标记**:按 `expected_revision`(未给出时用读到的 revision)对 `_system` 中的 Namespace 对象 CAS,置 `terminating = true`,并在 `terminating_epoch` 中记下该 namespace 当前的 epoch,此后每一步都只针对这一代(D43)。对象与 namespace 的数据不在同一 slot,无法一起原子更新,所以由这一步在 `_system` 内决出删除与并发更新的先后,此前不做任何不可逆操作(#1109)。明显不空的 namespace 在标记前就被拒绝,不留痕迹;
  1. `Store.terminateNamespace`:原子校验 epoch、判空并置 `terminating`,此后写入都被拒绝;此时才发现不空则撤销标记,返回 `NAMESPACE_NOT_EMPTY`;epoch 已不同(重建过,或时间线被替换)则撤销标记,返回 `ABORTED`(`REVISION_CONFLICT`),不碰数据;
  2. `Store.dropNamespace`:按同一 epoch 清理全部键,只留 `state`、`rev` 和 `lease:seq` 作为墓碑;
  3. 按标记后的 revision 删除 `_system` 中的 Namespace 对象,该 namespace 上的所有 watch 收到 `canceled`(`NAMESPACE_NOT_FOUND`)。
- **删除中的更新**:`terminating` 只由 server 设置。对象已标记时 Put 返回 `NOT_FOUND`(`NAMESPACE_NOT_FOUND`);不带 `expected_revision` 的 Put 由 server 按读到的 revision CAS,所以读取之后才开始的删除会让它以冲突失败,删除一旦标记就不会被更新覆盖。
- **中断恢复**:Reaper Leader 发现 `_system` 中有对象而 `state = terminating` 时,从第 2 步继续;对象已标记而 `state = active`,且标记已超过 1 分钟(留给仍在进行的请求),从第 1 步继续,不空或已是另一代则撤销标记;对象已标记而 `state` 不存在,直接删除对象。恢复用对象记下的 `terminating_epoch`,删除对象一律按标记后的 revision CAS,所以迟到的恢复不会删掉重建后的新对象(D43)。
- **数据丢失**:`_system` 中有未标记的对象而 `state` 不存在,说明该分片丢了数据。server 记录 ERROR 日志并执行 `createNamespace`,新 epoch 让客户端重新 List。`_system` 自身没有 `state`,说明整个 store 丢了数据:Reaper Leader 按首次启动重建 `_system`、`default` 和 bootstrap 管理员,其他 namespace 和对象无法恢复。
- 删除后重建的 namespace 沿用墓碑中的 revision 继续递增,所以旧 namespace 的 revision,例如客户端仍持有的 `If-Match`、`expected_revision`、`min_revision` 或分页游标,都对不上新 namespace 的对象(#1134)。epoch 仍换成新的随机值,客户端携带旧 `from_epoch` 时一律返回 `gone`。只有存储连墓碑一起丢失时 revision 才会复用,与丢写同属 §6.4 接受的风险。租约 id 的序号同样保留,重建后发出的租约 id 不会与客户端仍持有的旧 id 相同。

### 7.3 Watch 语义

- **顺序**:同一 namespace 内按 revision 全序;同一 revision 的事件作为一个整体应用,过大时分成多条 `Events`,以 `more` 标记(过滤后为空则不发送)。
- **投递**:单条流内恰好一次;跨重连至少一次,客户端丢弃 `revision ≤ 已应用 revision` 的批次即可去重。
- **起点**:`from_revision = 0` 先发 `Snapshot` 再发增量,`Snapshot` 携带 epoch;`from_revision = r` 必须携带 `from_epoch`(否则 `INVALID_ARGUMENT`),发送 `revision > r` 的事件;
  `from_epoch` 与当前 epoch 不同或 `r` 早于窗口 → `position_gone`;`r` 大于当前 revision → 等副本追上,超时后 Store 有这个位置则以 `UNAVAILABLE`(`REPLICA_NOT_READY`)结束流,否则 `position_gone`(D29)。
- **位置失效**:`position_gone` 是一条 `Gone` 消息,带现在最早可续传的 revision、当前 epoch 和原因 `GoneReason`:`COMPACTED`(创建时早于窗口)、`SLOW`(跟随中掉出窗口)、
  `EPOCH`(epoch 已更换)、`REGRESSION`(位置来自已丢失的时间线)、`PERMISSION`(可见范围随权限变化,从快照重新开始)。该 watch 随之结束,客户端重新 List 或不带位置重新 Watch;
  客户端不必区分原因,任何原因都同样重新开始,以后新增的原因也一样。
  原字段 `int64 gone = 5` 已删除,字段号和名称保留(`reserved`)。
- **慢消费者**:跟不上的 watcher 只是错过中间视图,再从事件窗口补齐,不占额外内存,也不阻塞其他 watcher;掉出窗口时以 `position_gone`(`SLOW`)结束该 watch,客户端重新 List。
- **进度书签**:空闲 watch 每 10 秒收到 `progress`。
- **权限**:创建时校验;`_system` 中的 Role / RoleBinding 变化后重新评估存量 watch,失去权限的收到 `canceled`(`PERMISSION_DENIED`),仍有权限但可见范围变了的收到 `position_gone`(`PERMISSION`)后重新开始。
  store 丢失数据后 `_system` 以新 epoch 重建,由新的 `NamespaceCache` 跟随,存量流跟着它继续重新评估;`_system` 不存在期间没有人能写它,不算权限变化,重建后的规则加载完成时按它评估一次。
- **配额**:单条流最多 1,000 个 watch,超出时该 Create 收到 `canceled`(`WATCH_QUOTA_EXCEEDED`;REST 侧为 429),流本身不中断。

### 7.4 Server 内部结构

技术栈:Spring Boot 4 + WebFlux(协程)+ Spring gRPC(grpc-kotlin stub),运行在 JDK 25(D27)。两个端口:`8080` HTTP(REST、SSE、
Dashboard 静态资源、Actuator),`9090` gRPC。Actuator 不需要 token,指标中有 namespace 名称,所以 `k8s/base` 用
`management.server.port` 把它移到 `8081`:探针和 Prometheus 直接访问 Pod,客户端用的 Service 不含这个端口;这个端口只提供 Actuator,API 和 Dashboard 在它上面返回 404(Spring 的管理上下文会继承应用上下文的路由,由 `ManagementPortFilter` 拦下)。server 的默认值
在 8.0 中仍是 `8080`,已经指向它的探针和抓取配置不受影响。

```
me.ahoo.cosky.server
├─ resource/   ResourceService:校验 → 鉴权 → Store.apply → 等待 min_revision;NamespaceLifecycle(删除的标记、终止、清理与撤销,D39、D43)、NamespaceReconciler
├─ watch/      NamespaceCache、WatchCache(管理全部 namespace)、WatchSession(单个 watch)、WatchService(两种协议共用:校验、授权、配额、进度、权限复核)、TopologyRecorder、AntiEntropy
├─ lease/      LeaseService、LeaseReaper(含回收保护)、LeaderElection
├─ auth/       TokenAuthenticator、OidcAuthenticator、Authorizer、Bootstrap
├─ view/       ServicesView、TopologyView、StatsView
├─ audit/      AuditLogger(结构化日志)
├─ adapter/
│  ├─ grpc/    gRPC 服务实现,仅协议映射
│  └─ rest/    REST / SSE 控制器,仅协议映射
└─ config/     Spring 配置与 @ConfigurationProperties
```

并发模型:
- 每个 `NamespaceCache` 由**一个协程**独占消费 `Store.changes`,状态以不可变持久化集合
  (`kotlinx.collections.immutable`)发布到 `AtomicReference`,读请求无锁、读到的总是某个完整 revision 的一致快照。
- 事件窗口是视图的一部分,与对象一起发布。
- 扇出:所有 watcher 收集同一个 `StateFlow<NamespaceView>`,每个 watcher 按自己的游标从窗口取事件。不需要每个 watcher 一个缓冲,慢消费者也无需特别判定(§7.3)。
- `min_revision` 等待:`NamespaceCache.revision` 是 `StateFlow<Long>`,`withTimeout { revision.first { it >= r } }`。
- `Authorizer` 根据 `_system` 缓存把每个主体的规则预编译为查找表,`_system` 变化时整体重建。
- **虚拟线程(D28)**:grpc-kotlin 服务和 REST handler 的协程都跑在虚拟线程 dispatcher 上,gRPC `ServerBuilder.executor` 和 `spring.threads.virtual.enabled=true` 同样使用虚拟线程。JWKS 拉取这类偶发阻塞因此不占用平台线程。
  扇出是纯计算的热路径,W2c 实测(§7.10)中位数没有差别,只有尾部比 `Dispatchers.Default` 高约一倍,且仍在目标之内,所以保留虚拟线程。

### 7.5 客户端细则

- **连接状态** `StateFlow<ConnectionState>`:`Connecting` → `Synced` ⇄ `Degraded`(断线,用本地视图服务)→ `Closed`。
- **快照定位(D26)**:用于同一磁盘上的进程重启。k8s 中只有挂了持久卷才有效;server 全挂且没有快照时,非 `optional` 的配置让新进程启动失败(fail fast),靠 server 多副本降低风险。
- **快照文件**:`<snapshotDir>/<serverKey>/<namespace>/<kind>[-<filter>].pb`,内容为当前视图(含 epoch 和 revision);变化后 1 秒防抖写入,先写临时文件再原子 rename。
  `<filter>` 是 Config 名或服务名的 SHA-256:253 字符的 Config 名加上前后缀会超过文件名上限,不区分大小写的文件系统上只差大小写的名字也会共用一个文件。
  `serverKey` 是端点列表和 token ID 的哈希,不需要新增 RPC,还能隔离同一主机上不同身份的进程。`snapshotDir` 默认 `~/.cosky`,可关闭。
- **快照安全**:不加密,客户端没有地方安全存放密钥。目录权限 `0700`、文件权限 `0600`,没有 POSIX 权限的文件系统(如 Windows)沿用所在目录的权限;`snapshot-include-config = false` 时 Config 不落盘。
- **启动**:有快照则立即以快照初始化 `StateFlow`(状态 `Degraded`),连接成功后从快照位置续传。`load()` 遇到只来自快照的视图时,最多等 1 秒等 server 的回应(快照、事件或进度书签),以免把过时的快照、或同一地址上另一个 server 的快照当作事实(例如快照里没有实例而 server 上有);流一结束(没有 server 应答)就立即用快照。这 1 秒从 watch 建立算起,每个 watch 只等一次:负载均衡的每次调用都会 `load()`,逐次等待会在 server 全部不可用时把每个业务调用拖慢 1 秒。server 对从快照位置续传的 watch,追上后立即发一次 `progress`,所以快照本就是最新的时候不必等满。
- **重连**:指数退避 100 ms → 10 s,带抖动,端点轮换;连接成功后立即发送 KeepAlive,不等下一周期。
  每次都新建 channel 并关闭旧的:多个端点时连下一个,只有一个端点时再连它一次。不能服务的副本(落后或读不到 store,D29)以结束整条流让客户端离开;复用原连接只会回到它,而到 Kubernetes Service 的新 TCP 连接可能落到另一个副本。channel 在锁外创建(工厂可能读 PEM 文件或做应用自己的事,会阻塞),同一次失败只换一次,关闭后创建的立即关闭;创建失败时保留当前 channel,下次失败再试下一个。
  server 默认在连接约 30 分钟(±10%)后结束它(`spring.grpc.server.keepalive.connection.max-age`,流再有 5 秒),客户端经 Service 重连,滚动更新或扩容后连接因此重新分布。
- **注册**:客户端本地记住全部注册;租约丢失(KeepAlive 返回 0 或 `LEASE_NOT_FOUND`)时等待 0–5 秒随机抖动,再重新 Grant 并重新 Put 全部实例;`attached_count` 少于本地注册数时只重新创建缺失的实例(D31)。
  KeepAlive 流因 `UNAVAILABLE` 等错误中断不算租约丢失。
  server 不可达时注册照常返回,同名替换也一样:客户端按名字记下 server 尚未确认的那次注册,续期恢复后重新 Put;不靠比较内容判断,因为它可能与之前确认的相同,而管理员已改过该实例(#1124)。这不从 `attached_count` 推断;这时才被拒绝的注册退回到它要替换的那一个。
  Put 遇到 `LEASE_NOT_FOUND` 同样是租约丢失:换上新租约后,在同一次加锁里把其余注册也立即写到新租约上,不等旧租约被回收时连同它们一起删除;没写成的标为未确认,随续期补发(#1220)。
  新名字的注册在途中被取消时,server 可能已经写入,而调用方没有句柄、客户端也已忘记它,实例会靠其他注册续期的共享租约一直存在。客户端记下它和当时的租约,随即并在每次续期时撤回:只删仍挂在那个租约上的实例,并按读到的 revision 条件删除,不碰之后同名的注册或别人的修改;同名再次注册则不再撤回(#1219)。副本的视图可能还没跟上这次写入,所以先问存储:以一个不可能匹配的 `expected_revision` 删除,冲突里带回存储中该名字的 revision(没有则为 0),什么也不改;存在时按这个 revision 读(`min_revision`)确认租约后条件删除;不存在的结论要等那次 Put 的期限过后才算数,之前它可能还会落地。租约上的实例总数证明不了是哪一个,不用它结束撤回。
- **分块**:收齐 `Snapshot` 与 `Events` 的全部分块后再更新 `StateFlow`,订阅者不会看到半个 revision。
- **被拒绝的 Watch**:收到 `canceled` 后每 5 秒重试,因为权限和 namespace 都可能变化。视图还未知时 `load()` 立即抛出该错误,不必等到超时;有快照时继续用快照服务。
- **低频重建**:每 `resync-interval`(默认 30 分钟,±20% 抖动)以 `from_revision = 0` 重建 Watch,用新快照替换视图,发现差异时记录指标。
- **关闭**:`close()` 在 3 秒内 Revoke 租约,超时则放弃,由 server 到期回收。
- **异常**:读取(`load` 等)抛 `CoSkyException`;写入(`Instances.register`、`Registration.close`)抛 gRPC 的 `StatusException`,带 server 返回的状态,`CoSkyException.from(e)` 在 server 给出原因时取出它(Java 中为静态方法)。server 不可达时注册照常返回,不抛异常。
- **token**:空白的 `token`(如 `${COSKY_TOKEN:}` 在变量未设置时)视为未设置,可以与 `tokenFile` 同时出现。
- **负载均衡**:`weight = 0` 的实例不参与选择;无可用实例时 `choose()` 返回 `null`。
- **虚拟线程(D28)**:快照写入等阻塞操作跑在虚拟线程上。客户端可能运行在 JDK 21–23,这些版本中 `synchronized` 内阻塞会占住载体线程(JEP 491 在 JDK 24 解决),所以客户端不在 `synchronized` 内阻塞;server 运行在 JDK 25,没有这个限制。

### 7.6 Server 配置项

| 属性 | 默认 | 说明 |
|---|---|---|
| `cosky.store.type` | `redis` | `redis` / `memory`(仅开发) |
| `cosky.store.redis.uri` | `redis://localhost:6379` | 支持 Sentinel / Cluster URI;Sentinel 下跟随 Sentinel 公布的主节点,主节点挂住时也随提升的副本切换;命令最多等 Redis 5 秒(URI 设了 `timeout` 时以它为准) |
| `cosky.store.redis.cluster` | `false` | URI 是 Redis Cluster 的种子节点;拓扑读取同样最多等一个节点 5 秒,拓扑每 5 秒和出现变化迹象时重读,主节点故障后跟上副本 |
| `cosky.store.redis.tail-poll-interval` | `1s` | 没有提示时每个 namespace 的兜底读取间隔(§6.1) |
| `cosky.auth.enabled` | `true` | 关闭后任何人都可以做任何事,只用于开发;对 Redis 存储关闭时启动记 ERROR,`cosky_auth_enabled` 为 0(D47) |
| `cosky.auth.bootstrap-token` | — | 没有 RoleBinding 时(首次启动、store 丢失全部数据后)创建 admin ServiceAccount;格式同普通 token,secret 至少 22 个 base62 字符(D47) |
| `cosky.auth.namespace-accounts` | `true` | 每个 namespace 有一个同名 ServiceAccount,在该 namespace 绑定 `client`,它的应用共用这个账号的 token(D45) |
| `cosky.auth.oidc.issuer` / `client-id` / `audience` / `groups-claim` / `scopes` | — / — / — / `groups` / `openid,profile` | 不配置则不启用 OIDC;`scopes` 是 Dashboard 登录时申请的范围,有些提供方要显式申请才返回分组 |
| `cosky.watch.window` | `10000` | 事件窗口,按事件计数,同时是日志的条数上限;应不小于 峰值事件速率 × 最长重连间隙(D29) |
| `cosky.view.topology-flush-interval` | `30s` | 拓扑边的写入间隔,保留 3 倍间隔(D30) |
| `cosky.watch.window-bytes` | `64MB` | 内存窗口和日志的字节上限,每个 namespace 一份(D36、D38) |
| `cosky.watch.progress-interval` | `10s` | |
| `cosky.watch.max-per-stream` | `1000` | |
| `cosky.watch.anti-entropy-interval` | `5m` | server 反熵周期(§6.1) |
| `cosky.lease.reaper-interval` | `1s` | |
| `cosky.lease.reaper-grace` | `30s` | 成为 Leader 或访问存储失败后的回收宽限;只在一个 namespace 失败时只宽限这个 namespace(§6.2) |
| `cosky.lease.reaper-max-per-tick` | `100` | 每个 namespace 每轮最多回收的租约数 |
| `cosky.lease.lock-ttl` | `15s` | 回收器 Leader 锁的有效期 |
| `cosky.lease.protection-threshold` / `protection-min-leases` / `protection-max-duration` | `0.5` / `10` / `5m` | 大比例到期暂停(§6.2) |
| `cosky.read.min-revision-timeout` | `3s` | |

单条消息上限(2 MiB,§4.6)、租约 TTL(默认 30 秒,范围 5–300 秒)和 Config 历史(20 个 revision)在 8.0 是固定值(`Limits`),不可配置。

启动时校验取值,不能工作的值以 StartupFailure 拒绝启动,消息写明属性和值:时长、数量、大小必须大于 0,只有 `reaper-grace`、`protection-max-duration`、`protection-min-leases` 可以为 0(关闭对应的保护);`protection-threshold` 在 0 到 1 之间;`lock-ttl` 必须长于 `reaper-interval`,否则锁在两次续期之间失效。只校验已知属性的值,不拒绝未知的 `cosky.*` 键:Kubernetes 会给每个 pod 注入名为 `cosky` 的 Service 的 `COSKY_SERVICE_HOST`、`COSKY_PORT` 等变量。

时长属性不带单位时按秒计算(`@DurationUnit(SECONDS)`),环境变量 `COSKY_LEASE_REAPER_GRACE=30` 即 30 秒;带单位(`500ms`、`5m`)时以单位为准。starter 的时长属性相同。server 和 starter 都随 jar 提供 `META-INF/spring-configuration-metadata.json`,描述与默认值同 wiki 的属性参考一致,测试对照两者和代码。

### 7.7 Spring Boot Starter

配置加载改用 Spring Boot **ConfigData API**,不再依赖 Spring Cloud bootstrap 上下文:

```yaml
spring:
  application.name: order-service
  config.import: "optional:cosky:order-service.yaml,cosky:shared/datasource.yaml"
cosky:
  endpoints: cosky.internal:9090
  token: ${COSKY_TOKEN:}   # 空白视为未设置
  # token-file: /var/run/secrets/cosky/token   # 或从文件读取(如挂载的 Secret),文件变化后重新读取,与 token 二选一
  tls:
    enabled: true          # 默认 false;信任 JVM 的信任库
    trusted-certificates: /etc/cosky/ca.pem   # 可选,私有 CA
  namespace: prod
  snapshot:
    enabled: true          # 默认 true;目录默认 ~/.cosky
    include-config: true
  registry:
    enabled: true          # 默认 true;service = spring.application.name
    weight: 1
    metadata: { zone: az1 }
  discovery:
    enabled: true
    load-timeout: 5s       # 首次读取一个 service 时等待视图可用的上限
  config:
    refresh.enabled: true
    load-timeout: 5s       # 导入一个 Config 时等待视图可用的上限
```

| 集成点 | 实现 |
|---|---|
| 配置加载 | `ConfigDataLocationResolver` + `ConfigDataLoader`,前缀 `cosky:`;按 `ConfigSpec.format` 选择解析器:YAML 和 JSON 用 YAML 解析器,PROPERTIES 用 properties 解析器,TEXT 整体成为一个以配置名命名的属性。Config 不存在,或超过 `config.load-timeout` 仍无法确定时,没有 `optional:` 的导入使启动失败。Spring 在确定 profile 之前就加载文档中的导入,确定后再解析一次:此时 `cosky.namespace` 或 `cosky.endpoints` 已不同,而 Config 已从原来的位置加载(如同一文件中某个 profile 的文档改了 namespace),则拒绝启动并说明如何调整,否则应用会带着另一个环境的配置运行。不改为确定 profile 之后才加载(Spring Cloud Config 的做法):那样 Config 总是高于同一文档的其他导入,也不能再设置 `spring.profiles.active`,会悄悄改变已有应用的行为。`application-<profile>.yaml` 在导入之后才读取,其中的设置对导入和客户端都不起作用,启动时记 WARN |
| 配置刷新 | Config 变化时发布 Spring Cloud `RefreshEvent`(classpath 有 `spring-cloud-context` 时生效)。以加载时看到的内容为基准(丢写后 revision 可能重复),所以加载后、开始监听前的变化不会漏;启动时不存在的 `optional:` Config 出现后同样触发。刷新失败(如内容无法解析)只记日志,旧值不变,下次变化继续刷新。Spring Cloud 刷新时只添加或替换属性源,从不删除,所以 `optional` 的 Config 消失时用同名的空属性源替换旧值;必选的 Config 消失时保留旧值并告警。某个 Config 的 `spring.config.import` 去掉了另一个 Config 时,后者的加载器不再运行,无从替换:每次刷新把这一轮导入的结果写进 Environment 后(刷新发布的 `EnvironmentChangeEvent`,在清空刷新作用域之前;自动刷新、应用自己调用 `ContextRefresher.refresh` 或只调用 `refreshEnvironment` 都会发出),把这一轮没有任何导入加载过的 Config 的属性源从 Environment 中移除,结束它的 Watch,再为移除的键发布 `EnvironmentChangeEvent`,让 `@ConfigurationProperties` 重新绑定;仍被另一个导入引用的照常保留。一轮导入以加载器实例为界:Spring 每轮都新建加载器。一轮还以 `EnvironmentPostProcessor` 为界:导入之前的一个开始新的一轮,最后一个标记这一轮完整走完。刷新失败不发事件,Environment 不变,它加载过什么也不计入下一轮;此后别处发布的 `EnvironmentChangeEvent`(如通过 `env` 端点设置属性)遇到的是没有走完的一轮,同样不清理(#1263);一轮什么都没加载时不清理,以免误删(#1221)。 |
| 服务发现 | `DiscoveryClient` 和 `ReactiveDiscoveryClient` 读本地视图;首次读取一个 service 时最多等待 `discovery.load-timeout`,避免把未知当成空。`getServices` 会 watch 整个 namespace 的 Instance,只在确实需要全量列表时才有这个开销 |
| 负载均衡 | 提供 Spring Cloud LoadBalancer 的 `ServiceInstanceListSupplier`,LB 算法交给 Spring Cloud |
| 注册 | `ServiceRegistry` + `AbstractAutoServiceRegistration`,Web 服务器就绪后注册。关闭时先注销:应用上下文发布 `ContextClosedEvent` 时(早于停止任何 Lifecycle)删除实例,消费者不再发来新请求,随后 Web 服务器优雅停机,处理完在途请求才停止,最后关闭客户端、Revoke 租约。父类在销毁时才注销,那时 Web 服务器早已拒绝连接,实例却还在列表里;上下文没有发布这个事件就关闭时(如启动失败)仍由它注销,两者只注销一次。Spring Cloud 的 Eureka 注册同样监听这个事件;遵守 `spring.cloud.service-registry.auto-registration.enabled`;独立的管理端口不算服务实例,不注册 |
| 健康检查 | `HealthIndicator` 映射 `ConnectionState`:只有 `CLOSED` 为 DOWN,`DEGRADED` 仍为 UP(应用靠本地视图继续工作,重启无益);状态写入 `connection` 明细。bean 名 `coskyHealthIndicator`,所以在 `/actuator/health` 中名为 `cosky`;`management.health.cosky.enabled=false` 关闭它 |

每个应用有自己的客户端,以 `spring.application.name` 命名,关闭一个应用不影响同一 JVM 中的其他应用:第一个导入在 bootstrap 上下文中创建它,刷新沿用它;bootstrap 上下文关闭时交给应用上下文,随应用上下文关闭;启动时没有导入则由自动配置创建,并放进 Spring Cloud 为刷新保留的 bootstrap 上下文,刷新新增的导入同样沿用它;启动在应用上下文能关闭它之前失败(如必选 Config 不存在,或交接之后、上下文刷新之前失败)时立即关闭。

应用自己定义的 bean 取代 starter 的:名为 `coskyHealthIndicator` 的 bean,或类型为 `CoSkyDiscoveryClient`、`CoSkyReactiveDiscoveryClient`、`CoSkyServiceRegistry`、`CoSkyAutoServiceRegistration` 的 bean(`@ConditionalOnMissingBean`)。starter 的公开 API 是 `CoSkyAutoConfiguration`(供 exclude)、`CoSkyProperties` 的属性、Spring Cloud 接口的实现和 `RegistrationRefusedException` 的属性;嵌套的配置类、`CoSkyLoadBalancing`、`CoSkyProperties.toOptions` 等是 `internal`,`CoSkyApplicationClient` 是 `@InternalCoSkyApi`。`@Bean` 方法不能是 `internal`:Kotlin 会改写它的 JVM 名,bean 名随之改变。

刷新事件在专用的平台线程上发布,这是 D28 的例外:`ContextRefresher.refresh` 是 `synchronized` 的,导入又在其中阻塞,JDK 21–23 上放在虚拟线程会占住 client 自己也需要的载体线程。

### 7.8 鉴权细则

- **Token 格式**:`cosky_<tokenId>_<secret>`,`secret` 为 32 字节随机数的 base62。按 `tokenId` 查找,常量时间比较 `sha256(secret)`。
- **Token 管理**:`POST /v1/serviceaccounts/{name}/tokens` 创建并**只返回一次明文**,同时返回 ServiceAccount 的新 revision;`DELETE …/tokens/{id}` 吊销,返回 `{revision, deleted}`,
  账号没有这个 token 时 `deleted = false`,不算错误。两者都接受 `If-Match`(ServiceAccount 的 revision),与最新写入比较,不一致返回 `REVISION_CONFLICT`;
  不带时以 CAS 写入,中途有写入就在最新的账号上重做。每个账号最多 2 个有效 token,用于轮换。
- **OIDC**:server 作为资源服务器,校验 Bearer JWT(JWKS 缓存,`iss` / `aud` / `exp`);取不到密钥时返回 `UNAVAILABLE`(`IDENTITY_PROVIDER_UNAVAILABLE`),不算 token 无效;Dashboard 在浏览器内完成授权码 + PKCE,到期前用 refresh token 续期,退出时结束服务商的会话(D37)。server 首次用到时才连接服务商,连接和读取各限 5 秒。
- **授权判定(D24)**:请求 `(subject, verb, kind, namespace, name)` 命中任一绑定角色的任一规则即放行。
  规则生效的 namespace 是 `Rule.namespaces` 与 `RoleBinding.namespaces` 的交集;全局对象的 namespace 为 `_system`。
- **不能越权授予(D46)**:参照 Kubernetes RBAC 的 escalate / bind 规则,只能授予自己已持有的权限。
  - 写 Role(Put):调用者必须已经持有新 Role 的每条规则,在规则列出的每个 namespace 中。`*` 表示所有 namespace,包括以后创建的,只有调用者在 `*` 上持有才算;规则的 `names` 必须被调用者在同一 verb、kind、namespace 上的权限覆盖(以 `*` 结尾的前缀覆盖它下面的名称和更长的前缀),为空时要求调用者也不受名称限制。修改调用者自己绑定的 Role 同样按新规则判断。
  - 写 RoleBinding:调用者必须持有所绑角色在绑定 namespace 中授予的全部规则,即每条规则与绑定 namespace 的交集(D24)。内置角色同样按其规则判断;`service` 按每个主体展开,USER / SERVICE_ACCOUNT 主体只写同名服务的 Instance,GROUP 主体的成员名事先不知道,按不限名称计。所绑 Role 不存在时按 `admin` 计:以后创建的 Role 会通过这个绑定生效,只有在绑定 namespace 中持有全部权限才能预先绑定。
  - 为 ServiceAccount 创建 token:调用者必须持有该账号绑定的全部规则(在各自生效的 namespace 中)。token 就是这个账号。namespace 的默认账号(D45)始终按在该 namespace 绑定 `client` 计,不论它的绑定此刻是什么:绑定被删除或替换后 server 会恢复它,这期间创建的 token 随即获得同样的权限。
  - 全局 kind 只存在于 `_system`,Config 和 Instance 只存在于业务 namespace:规则在其他 namespace 上不授予任何东西,不参与比较;全局 kind 的 `*` 按 `_system` 比较。
  - 判断读取 `_system` 在存储最新写入时的访问模型(副本先追上,与 token 端点相同),还没看到权限被收回的副本不能被用来越权。不满足时返回 `PERMISSION_DENIED`,消息说明缺少哪一项(verb、kind、namespace 和名称)。
  - admin 持有全部,不受影响;关闭鉴权时不检查;server 自己写入的 namespace 默认账号与 bootstrap 管理员直接写存储(actor `system`),不经过这项检查。删除 Role 或 RoleBinding 只会收回权限,不检查。
- **`Rule.names`**:为空匹配全部;否则是精确值或以 `*` 结尾的前缀,比较 Config 名、Instance 的 `spec.service`、其他 kind 的对象名。
  Instance 按服务授权,否则账号可以冒充其他服务注册:Put 校验新对象的 `spec.service`,覆盖已有对象时还校验旧对象的;Delete 校验现有对象。校验的必须是写入实际作用的那个对象:请求带期望 revision 时按该 revision 读取,由存储的 CAS 保证;不带时按存储的最新写入读取,再用读到的 revision 做 CAS,中途有写入就重新读取判定,避免落后的副本把写入放到它还没看到的、别的服务的实例上;期望 revision 超出存储已到达的位置时不可能匹配,直接交给存储拒绝,返回对象当前的 revision,不等副本追上。
  List / Watch 整个 kind 时按规则过滤结果,不拒绝请求。
- **Views**:需要对应 namespace 的 `INSTANCE` `GET` 权限,且规则的 `names` 为空,因为视图是全量数据。
- **租约**:Lease 不是资源。Grant 需要该 namespace 的 `INSTANCE` `PUT` 权限,调用者记为所有者;KeepAlive、Revoke,以及把 Instance 挂到租约上都只允许所有者,否则 `PERMISSION_DENIED`;Instance 留在原租约上不算挂载,有写权限即可修改,这样运维才能摘流应用注册的实例。
  `ObjectMeta.lease` 对读者可见,所以安全性不依赖 id 保密。管理员清理实例用 Delete。server 在一条 KeepAlive 流内缓存校验结果,只有首次访问存储。

  内置 `service` 角色按主体展开:Instance 的 PUT / DELETE 规则的 `names` 是主体自己的名字,所以 ServiceAccount `order` 绑定 `service` 后只能注册服务 `order`,Config 和其他服务的 Instance 仍可读。
  更细的范围(只读自己的 Config 等)用自定义 Role,示例(RoleBinding 再用 `namespaces = ["prod"]` 限定范围):

  ```yaml
  rules:
    - { kinds: [INSTANCE], namespaces: ["*"], verbs: [PUT, DELETE], names: [order] }
    - { kinds: [INSTANCE], namespaces: ["*"], verbs: [GET, WATCH] }
    - { kinds: [CONFIG], namespaces: ["*"], verbs: [GET, WATCH], names: [order-service.yaml, "shared/*"] }
  ```
- **吊销**:token 被吊销后,它打开的 Watch 和 KeepAlive 流以 `UNAUTHENTICATED` 结束。ServiceAccount token 到期只在 `_system` 变化或下一次续期时才会发现,所以长期空闲的 Watch 可能略晚结束。OIDC 的 ID token 到期时,它打开的流按时结束:server 不记录人员,被移出服务商某个组的人只能这样失去该组的权限;Dashboard 收到 `UNAUTHENTICATED` 的 `canceled` 后用续期后的 token 重新打开。
- **`ServiceAccount.tokens` 只读**:Put 时保留已有 token,忽略请求中的值;token 只能通过 token 端点管理。
- **TLS**:两个端口均支持 TLS,生产环境建议开启:server 用 Spring 的 `server.ssl.bundle` 和 `spring.grpc.server.ssl.bundle`,客户端用 `cosky.tls.enabled`,私有 CA 再加 `cosky.tls.trusted-certificates`。没有开启时 token 明文经过网络。mTLS 留作后续。
- **审计日志**:logger `cosky.audit`,JSON 一行一事件:`time, subject, verb, kind, namespace, name, revision, result, remote`。

### 7.9 可观测性

| 指标 | 类型 | 说明 |
|---|---|---|
| `cosky_store_apply_seconds` | Timer(直方图,1 ms 到 10 s 的固定桶) | 写入耗时;各副本的桶可以相加后取分位数 |
| `cosky_store_failures_total{operation}` | Counter | 本副本访问存储失败(`StoreUnavailableException`)的次数,`operation` 是 Store SPI 的方法名,如 `tryLock`、`apply`;每个副本的 Reaper 每个间隔都申请锁,所以断开的副本空闲时也计数。Redis store 跟随 namespace 的 tail 自己重试,不计入 |
| `cosky_cache_revision{namespace}` | Gauge | 已应用 revision |
| `cosky_cache_lag_seconds{namespace}` | Gauge | 写入 → 进入缓存的延迟 |
| `cosky_watch_active` | Gauge | 活跃 watch 数 |
| `cosky_watch_events_sent_total` | Counter | 发给 watcher 的事件数 |
| `cosky_watch_gone_total{reason}` | Counter | `compacted` / `slow` / `regression` / `epoch`,即 `GoneReason` 去掉前缀的小写;不计 `PERMISSION`,它与窗口无关;滚动重启后看这个指标判断窗口是否够大(D29) |
| `cosky_lease_active{namespace}` / `cosky_lease_expired_total{namespace}` | Gauge / Counter | 只由回收 Leader 上报:卸任时移除 gauge,不再管理的 namespace 也移除;跨副本对 gauge 取 `max`,Leader 切换的一刻也不会重复 |
| `cosky_lease_protection_active{namespace}` | Gauge | 大比例到期暂停中(§6.2),同样只由回收 Leader 上报 |
| `cosky_reaper_failures_total{namespace}` | Counter | 回收 Leader 回收或巡检这个 namespace 时存储失败的次数,其他 namespace 照常进行(§6.2) |
| `cosky_revision_regression_total` | Counter | §6.4 |
| `cosky_anti_entropy_drift_total{namespace}` | Counter | 反熵发现不一致(§6.1) |
| `cosky_auth_failures_total{reason}` | Counter | `missing`:没有 token(或为空);`invalid`:格式不对、未知、已吊销或已过期的 token,或 OIDC 校验不通过的 ID token;`unavailable`:无法判定,如访问规则加载中、身份提供方不可达。告警看 `missing` 和 `invalid`,不看 `unavailable`:它随故障出现,由其他指标发现 |
| `cosky_auth_enabled` | Gauge | 1 开启鉴权,0 关闭:关闭时所有调用者都是 admin(D47) |

namespace 删除(或本副本不再跟随它)时,它的 `cosky_cache_revision`、`cosky_cache_lag_seconds`、租约 gauge 和计数器随之移除,不留下停在最后一个值的序列。

- 就绪探针:全部 namespace 完成初始加载后才就绪。不探测 Redis:它是共享依赖,否则一次故障切换会让所有副本同时退出 Service,而它们还能提供已知的数据。代价是单个副本与 Redis 断开时继续提供旧数据,靠 `cosky_store_failures_total` 或比较各副本的 `cosky_cache_revision` 发现。
- 链路追踪:Micrometer Tracing(OpenTelemetry)覆盖 gRPC 与 HTTP,默认采样 10%(`management.tracing.sampling.probability`)。设置 `management.opentelemetry.tracing.export.otlp.endpoint`(如 `http://collector:4318/v1/traces`)后通过 OTLP 导出,否则不发送。
- 开发模式:`--dev` 等价于 `cosky.store.type=memory` 加 `cosky.auth.enabled=false`,不需要 Redis,数据不落盘。
- 关闭鉴权:对 Redis 存储关闭时,启动记一条 ERROR 日志,说明所有调用者都是 admin;内存存储(开发)记 WARN。不拒绝启动(D47)。
- 客户端:`CoSkyClient.connectionState` 给出连接状态,starter 据此提供健康检查。watch 延迟、快照年龄等客户端指标留作后续:指标只增不改,RC 之后也可以加。

### 7.10 性能目标

| 指标 | 目标 |
|---|---|
| 单 namespace 规模 | 50,000 实例、10,000 Config |
| 单 server 副本 | 20,000 客户端连接、100,000 watch |
| 写入延迟 | p99 < 20 ms(同机房) |
| 变更传播 | 写入确认 → 客户端收到事件 p99 < 500 ms |
| 客户端热路径 | `choose()` / 读配置零分配、不挂起 |
| server 内存 | 约 1 KB / 实例(50,000 实例约 50 MB) |

W2c 粗测,JDK 25、10 核,单进程内,**不含网络和序列化**,事件样本只有 50 个:

| 项目 | 默认对象头 | 紧凑对象头 |
|---|---|---|
| 单实例内存 | 1,115 B | 1,012 B |
| 单 watch 内存(不含连接和 gRPC 流) | 847 B | 802 B |

| 把一个事件扇出到 100,000 个 watch | p50 | 最大值 | 建立这些 watch |
|---|---|---|---|
| 虚拟线程 | 111 ms | 298 ms | 0.8 s |
| `Dispatchers.Default` | 119 ms | 152 ms | 0.37 s |

每个 watch 都收到每个事件,是最坏情况。实例内存符合目标,紧凑对象头(JEP 519)再省约 9%,server 镜像应开启。

W4a 实测(`LoadMeasurement`、`HotPathBenchmark`):**经过真实 gRPC 和序列化**,server 单独一个 JVM(JDK 25,紧凑对象头),连 Redis 7.4 容器。压测端和 server 在同一台 10 核、16 GB 的笔记本上争抢 CPU,走本机回环,所以这些数字只说明数量级。

| 目标 | 结果 | 判断 |
|---|---|---|
| 50,000 实例、10,000 Config | 64 并发写入 7 秒写完;第二个副本从 Redis 全量加载后 2–3.5 秒就绪 | 达到 |
| 约 1 KB / 实例 | 6 万个对象占 86 MB,约 1.5 KB / 对象(含按 service 的索引和事件窗口) | 略超 |
| 写入 p99 < 20 ms | 16 个并发写入者约 12,000 次/秒时 p99 为 2 ms,最大 8 ms;本机回环,没有真实网络。beta 前在模拟网络上复测:Redis 和客户端各相距 6 ms 时单个写入者 p99 15 ms;各段丢包 1% 时 232 ms,是 TCP 的重发超时 | 达到;丢包 1% 时达不到 |
| 20,000 连接、100,000 watch | 全部成功,7 秒建完,堆增加约 370 MB,即约 19 KB / 连接。之前停在约 15,000,是因为压测端在 macOS 上用完了约 16,000 个临时端口,改在 Linux 容器中压测后不再受限 | 达到 |
| 传播 p99 < 500 ms | 每个事件投递给所有连接时:5,000 连接 89 ms,10,000 连接 135 ms,20,000 连接 4 次运行为 154–189 ms,最大 188–400 ms。之前 20,000 连接时偶尔出现 1–10 秒的长尾(最早一次 5.8 秒),来自压测端:gRPC 客户端默认的线程池为每条繁忙的流开一个线程,约 900 个线程与 server 争抢同样的 10 个核;那时 server 没有 GC,也没有慢的 Redis 命令。回调改在传输线程上执行后长尾消失 | 达到 |
| `choose()` / 读配置零分配 | `choose()` 24–58 Mops/s,读配置约 1,500 Mops/s,都约为 0 B/op | 达到 |

传播接近上限的是最坏情况:所有连接都 watch 同一个 service,压测端还要在同一台机器上收下每一份。真实流量中,一个事件只投递给依赖该 service 的连接。

**窗口(D29)**:写入持续进行时杀掉一个副本,100 个客户端重连到另一个副本,所有客户端都 watch 同一个 service:

| 写入速率 | 窗口 | 客户端 | 每秒投递 | `gone` |
|---|---|---|---|---|
| 约 160 / 秒 | 10,000 | 100 | 约 1.6 万 | 0 |
| 约 1,600 / 秒 | 10,000 | 5 / 20 | 约 0.8 万 / 3.2 万 | 0 |
| 约 1,600 / 秒 | 10,000 | 100 | 约 16 万 | 97–100 |
| 约 1,500 / 秒 | 50,000 | 100 | 约 15 万 | 0 |

`gone` 只在投递跟不上时出现:每秒 16 万次投递时,位置落后超过 10,000 个事件(约 6 秒)。它的代价只是重新 List 这一个 service,所以默认值保持 10,000;事件窗口可通过 `cosky_watch_gone_total` 观察,需要时调大。

**大 Config(D36)**:server 使用 512 MB 堆,连续写同一个 1 MB 的 Config。

| 版本 | 写入 | 堆 | Redis |
|---|---|---|---|
| 没有字节上限 | 约 500 次后开始失败 | 达到 510 MB | 509 MB(484 次) |
| 内存窗口 64 MB(D36) | 800 次全部成功 | 稳定在约 120 MB | 825 MB(800 次) |
| 日志也限 64 MB(D38) | 800 次全部成功 | 稳定在约 120 MB | 92 MB(800 次) |

Redis 剩下的是 64 MB 日志和这个 Config 的 20 个历史版本。重启后 4 秒就绪,窗口从同一份日志预填。裁剪对写入速率没有可见影响:交替运行时,16 个写者分别为约 11,400 和 9,600 次/秒(裁剪)、11,500 和 10,400 次/秒(`MAXLEN`)。

压测也发现并修复了一个缺陷:一个 watch 的初始快照曾要扫描整个 namespace,6 万个对象时 10 分钟建不完 10 万个 watch。现在按 service 建索引,索引约占 5 MB。

### 7.11 测试策略

- `conformance-test` 提供抽象测试类,内存 Store 与 Redis Store 必须通过同一套用例;协议层用例通过 client 驱动 server。
  各实现提供钩子 `loseWritesAfter(namespace, revision)` 模拟丢写,让分叉检测进入同一套用例。
- Redis 测试改用 **Testcontainers**,不再要求本地运行 Redis;Cluster 下必须覆盖多 namespace 跨 slot 追尾。
- 端到端故障注入(Toxiproxy):Redis 重启、server 实例被杀、网络分区、主从切换丢写。必须通过:
  - Redis 或全部 server 不可用超过 TTL 后恢复、客户端与 server 分区超过 TTL:存活实例不被删除,不产生 DELETE 事件。
  - 丢写后 revision 涨回原值、namespace 删除重建:客户端收到 `gone` 并收敛到新视图。
- 性能:JMH 覆盖客户端热路径与 server 扇出;压测工具在 W4 交付。
- 覆盖率门槛保持 90% 行 / 70% 分支。

---

## 8. 现有组件去向

| 现有 | 去向 |
|---|---|
| 18 个业务 Lua 脚本 + 2 个 lib、用户/RBAC/审计 6 个脚本 | `store-redis` 中少量通用脚本(§5.2) |
| `DiscoveryKeyGenerator` / `ConfigKeyGenerator` + Lua 同步测试 | 删除;键规则仅在 `store-redis` 定义一次 |
| Redis Pub/Sub + `RedisEventListenerContainer` 系列 | Redis Stream + server Watch Cache;Pub/Sub 只保留为追尾的唤醒提示 |
| `ReactiveWatchCache`(Reactor Sinks + resync + 回读) | 删除;client 以 `StateFlow` + 按 revision 应用事件实现,resync 由低频反熵替代(§6.1、§7.5) |
| `RenewInstanceService` + `registry_reap.lua` | client 租约保活 + server Reaper |
| `ConsistencyRedisServiceDiscovery` 的过期过滤 | 删除,过期以 DELETE 事件表达 |
| `RedisServiceStatistic` + `StatServiceScheduler` + 互斥锁 | Views(Watch Cache 内存计算) |
| `TopologyRecordingServiceDiscovery` / `RedisServiceTopology` | server 基于 Watch 订阅派生 |
| `UserService` / `RbacService` / `AuditLogService` / `CoSkyPolicy` | ServiceAccount / Role / RoleBinding 资源 + OIDC + revision 审计 |
| `ServiceInstance` 接口 + 委托 + `withXxx` | proto 生成的 `Resource` / `InstanceSpec` |
| 3 种加权随机 LB | 加权随机 + 轮询 |
| `setService` / 空服务 | 删除,服务是实例的派生视图 |

---

## 9. 关键权衡

| 取舍 | 代价 | 缓解 |
|---|---|---|
| 引入服务端,多一跳 | 写延迟多一个 RTT,部署多一个组件 | 读走本地快照;server 无状态可水平扩容;提供单镜像 + Helm |
| server 成为关键路径 | server 全挂时不能注册 / 改配置;没有持久快照的新进程启动失败 | 运行中进程继续用内存视图;快照目录持久化时新进程可用旧视图(§7.5);server 多副本;恢复时由回收保护避免清空实例(§6.2) |
| 回收保护 | 真实的大面积崩溃时,死实例最多多保留 5 分钟 | 调用方重试与熔断;指标告警;阈值可配置 |
| Pub/Sub → Stream | Stream 占内存 | 按条数和字节数裁剪(D38) + `gone` 重新 List |
| 提示 + 兜底轮询 | Redis 负载随 副本数 × namespace 数 增长 | 正常靠提示驱动;轮询是非阻塞小脚本,间隔可调 |
| namespace 绑定单分片 | 单 namespace 吞吐受限于单 Redis 分片 | 显式约束;读压力由 Watch Cache 吸收 |
| Redis 持久性 | 主从切换可能丢约 1 秒写入 | AOF + epoch 与分叉检测 + 低频反熵;未来可加 PostgreSQL Store |
| 去掉内置用户密码 | 无 OIDC 的小团队要用 token 登录 Dashboard | bootstrap token + ServiceAccount 足够覆盖 |

---

## 10. 实施计划

里程碑、任务波次、验收标准、进度与待讨论问题见 [roadmap.md](roadmap.md)。
