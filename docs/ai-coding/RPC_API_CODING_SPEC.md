# RPC API 协作规范

## 契约归属

- 跨服务 Dubbo RPC 接口、DTO、枚举和值对象统一维护在同级 `../rpc-api`。
- 当前服务只实现或调用 `rpc-api` 中的契约，不在本仓库复制接口和 DTO。
- `utils` 只提供 Dubbo 上下文透传、公共配置、公共工具和中间件适配，不维护业务 RPC 契约。

## 当前服务角色

- `user` 是用户中心 provider，可以用 `@DubboService` 实现 `com.kellen.rpc.user.*` 契约。
- provider 返回 DTO 前必须完成租户、权限、数据范围、敏感字段脱敏和内部异常收敛。
- provider 不返回 `AuthUser`、Mapper、Entity、Page 对象或数据库内部模型。

## 依赖和 CI

- Gradle 依赖使用 `implementation "com:rpc-api:${rpcApiVersion}"`，与同级 `../rpc-api` 的实际发布坐标保持一致。
- 本地联调前先在 `../rpc-api` 执行 `./gradlew publishToMavenLocal`。
- CI 必须先 checkout `sunkailun1992/rpc-api` 并 `publishToMavenLocal`，再编译本服务。
- 修改 RPC 契约时，至少同步编译 `../rpc-api`、当前 provider 和直接 consumer。

## 上下文

- 登录用户、租户、数据源、Seata XID、请求 ID、版本号、流量泳道等横切上下文优先由 Dubbo attachment/filter 透传。
- 确实作为业务查询条件的字段可以保留在接口参数中，例如显式查询指定租户用户。

`SecurityContextRpcService`（契约在 utils）是认证横切的特例：各服务的资源服务器校验完 Keycloak 访问令牌后，按令牌里的 `user_id` 与请求的活动租户向 user 取业务上下文（权限码、角色、部门、数据范围、可访问租户、启停状态）。输入不含令牌，调用方 attachment 不能代替令牌校验；provider 查询时短暂忽略租户与数据权限，结束后原样恢复调用方的上下文。

服务身份第三期（utils 2.2.5 起）由 `UserContextRpcService#current()`（契约也在 utils）取代它：没有参数，用户与租户取自 utils 提供方过滤器验过、放在线程上的事务令牌；结果为 `OK` 且登记的 Keycloak 用户 ID 等于令牌的 `idp_sub` 才签名返回（`fleet-ctx+jwt`，5 分钟），否则只回状态；线程上没有令牌回 `FORBIDDEN`。`SecurityContextRpcService` 只在用户上下文模式 `off` 时用。`UserRpcService#getUserById` 的租户参数在线程上有用户上下文时要是调用用户能访问的租户（平台超级管理员除外）：strict 拒绝，permissive 只记 `would_reject`。

## 幂等声明（utils 2.1.1 起）

- utils 的 Dubbo 调用端统一重试只对提供方声明了幂等的方法，在请求发出后的连接类失败时重试；没声明的方法只在请求没发出时重试。
- 只在读实现确认不改业务状态（为执行本身写的日志、审计、评估记录不算）后，在实现类的 `@DubboService(methods = @Method(name = "<方法名>", parameters = {"idempotent", "true"}))` 上逐个方法声明；写方法不声明，拿不准就不声明。
- 不要写在服务级 `@DubboService(parameters = ...)` 上：服务级的 `idempotent` 对全部方法生效，包括以后新增的写方法。
- 本仓库已声明：`SecurityContextRpcService.resolve`、`UserContextRpcService.current`、`UserRpcService.getUserById`（都只读；`current` 的签名不改任何状态）。
- 本仓库已声明的方法与护栏由 `DubboIdempotentDeclarationTest` 锁定；规则见 utils `docs/ai-coding/RPC_API_CODING_SPEC.md`「调用端统一重试」。
