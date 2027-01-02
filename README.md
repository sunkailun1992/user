# User 服务说明

`user` 是用户中心微服务，负责真实用户体系、认证授权、租户、角色和权限资源管理。

个人公共库是 `com:utils`（版本以 `build.gradle` 为准）、`com:rpc-api:2.0.0`。个人与美联共用同一阿里云私有 Maven 地址：个人沿用 `com` group，公司保留 `com.kellen` group；artifact 名仍为 `utils` / `rpc-api`，Java package 不随 Maven 坐标改变。公共库须先完成 Maven Local 验证并独立发布私库，消费者再按精确坐标拉取；已有同版制品不得覆盖。

## 启动入口

主应用类为 `com.kellen.UserApplication`，IDE 可直接运行该类。Gradle `bootRun` 与可执行 JAR 的入口由 `springBoot.mainClass` 统一指定；仍使用 `./gradlew bootRun` 或 `java -jar build/libs/user.jar`，工作目录保持为当前服务仓库根目录。

## 技术基线

- Java 21
- Spring Boot 4.1.3
- Spring Cloud 2025.1.5
- Spring Cloud Alibaba 2025.1.0.0
- Nacos Client 3.3.0
- Seata Server 2.7.0
- Seata Client 2.6.0
- MyBatis-Plus
- 公共能力依赖 `com:utils`
- 跨服务契约依赖 `com:rpc-api:2.0.0`
- 登录与令牌：Keycloak 26（NAS，`github-dev` 域），本服务是 OAuth2 资源服务器（经 `com:utils` 自动配置）
- 消息队列：RocketMQ（经 `com:utils` 的消息模块）

## 服务职责

当前服务负责以下业务：

- 租户管理
- 部门管理
- 用户管理
- 角色管理
- 权限资源管理
- 用户角色授权
- 角色资源授权
- 角色数据范围授权
- Keycloak 账号同步（登录、口令与令牌在 Keycloak）
- 业务上下文提供方：按访问令牌给出权限码、角色、部门、数据范围与可访问租户（Dubbo `SecurityContextRpcService`）
- 当前用户资源查询
- 新建账号后发“账号已创建”事件（RocketMQ），message 据此发欢迎站内信

`user` 与 `message` 是同级独立业务模块，可通过 API 互相调用；公共工具、认证上下文、多租户、统一返回、统一异常、数据权限、MyBatis-Plus 公共配置等底层能力统一复用同级 `utils` 项目，不在业务服务内重复实现。

## 认证与授权

第5阶段起登录、口令、令牌签发、注销与机器到机器凭证都在 Keycloak（`github-dev` 域，由 `../utils/ops/keycloak/terraform` 管理）：浏览器经网关 BFF 登录（授权码加 PKCE），服务与脚本带 Bearer 访问令牌。user 不再签发或校验自签 JWT；登录、刷新、注销会话，第三方 HMAC 会话与开放接口签名校验，`/oauth2/*` 与发现文档，OAuth 客户端管理接口都已删除，不留兼容层。

user 自己是资源服务器（`com:utils` 自动配置）：校验访问令牌的签发方、受众 `github-api` 与有效期，按令牌里的 `user_id` 与请求头 `X-Tenant-Id` 取业务上下文（权限码、`ROLE_<角色编码>`、`ROLE_<管理员分类>`、部门、数据范围、可访问租户）。角色编码不能用管理员分类的保留名（`PLATFORM_SUPER_ADMIN`、`TENANT_ADMIN`），建、改角色时拒绝，拼权限时跳过残留的重名角色。其他服务经 Dubbo 向 user 取同一份上下文：用户上下文模式 `off` 时调 `SecurityContextRpcService`，其余模式凭事务令牌调 `UserContextRpcService` 取签名的上下文；user 自己在本地计算（bean 名 `securityContextSource`），不经 Dubbo、不申请事务令牌，模式不是 `off` 时同样签名后缓存。

服务身份第三期（1.6.8 起）user 还是事务令牌服务，规则见 `../utils/docs/ai-coding/AUTH_SPEC.md` 的“用户上下文令牌”一节：`POST /internal/tts/token` 按 RFC 8693 用外部请求的访问令牌换事务令牌（`txntoken+jwt`，300 秒），申请方按客户端证书认（RFC 8705 `tls_client_auth`），只收 Nacos `fleet.security.tts.requesters` 登记的服务；`GET /internal/tts/jwks` 发布公钥集合。两条路径只给策略表 HTTP 路由 `user-tts` 登记的调用方。签名用 OpenBao Transit 的 `fleet-txn-token` 钥（ES256，不可导出，每周自动加一版），新版本先发布进公钥集合、满 10 分钟才用来签名；user 以证书登录 OpenBao 的 `user-tts` 角色，只许用这把钥签名、读公钥。用户上下文模式（Nacos `FLEET_SECURITY` 的 `fleet.security.user-context.mode`）缺省 `off`。

当前用户接口在 `com.kellen.auth.controller.AuthController`：

| 方法 | 地址 | 说明 |
| --- | --- | --- |
| `GET` | `/auth/current/resources` | 当前用户的用户名与昵称，以及在活动租户下的前端菜单、后端权限码与可切换租户（登录在 Keycloak，admin-web 从这里拿当前用户的资料） |
| `GET` | `/auth/current/tenants` | 当前用户可切换的启用租户，切换时在请求头 `X-Tenant-Id` 里指定 |

两者都要求 `user:auth:resources`。未登录或令牌无效返回 401（A0220），停用、租户不可访问或缺权限返回 403（A0301），业务上下文暂时取不到返回 503（C0110）。

### 账号同步

admin-web 经 `/auth/manage/users` 建、改、停用、删除账号与重置口令时，user 经 Keycloak Admin REST API 同步（`KeycloakAccountClient`，客户端凭证 `github-user-admin`，服务账号只有 manage-users、view-users）：

- 建账号：在 Keycloak 建登录账号，带属性 `user_id`（业务用户 ID）、昵称（`firstName`）与临时口令，首次登录必须改口令；Keycloak 用户 ID 回填 `auth_user.idp_subject`。
- 改用户名或昵称、启停、重置口令（设为临时口令）、删除账号都同步到 Keycloak；用户名与昵称以 user 为准，用户在 Keycloak 账号控制台只能看不能改。
- Keycloak 调用失败时本地事务回滚；建好 Keycloak 账号后本地事务回滚的，补偿删除该账号。Keycloak 用户名全域唯一，与其他租户的用户重名时返回「用户名已存在」（A0111）。
- 还没有 Keycloak 账号的旧数据（账号迁移前）只改本地资料，这时改口令明确报错（A0201），不静默跳过。
- user 库不存口令（Flyway V6 删除 `auth_user.password`）。

### 业务上下文缓存

utils 的 `SecurityUserCache` 缓存业务上下文（本实例 30 秒，Redis 副本按用户版本号区分）。下面的改动由 `AuthSecurityContextInvalidator` 让受影响用户换版本，事务提交后才换，回滚不换（提交前换的话，并发请求可能读到旧数据又按新版本缓存）：

| 改动 | 受影响用户 |
| --- | --- |
| 用户建、改、删 | 该用户 |
| 用户角色授权 | 该用户 |
| 角色资源、角色数据范围部门、角色改删 | 角色下的用户 |
| 权限资源改删 | 绑定了该资源的角色下的用户 |
| 部门建改删、租户改删 | 归属与关联该租户的用户、平台超级管理员 |
| 新建租户 | 平台超级管理员 |

## 基础设施地址

除 `application.yml` 中连接 Nacos 自身的启动入口外，PostgreSQL、Redis、RocketMQ、Seata、Elasticsearch、Kibana 等基础设施地址统一放在 Nacos `reuse-configuration.yaml`。

蒲公英、Tailscale、节点小宝等组网地址变化时，优先只修改 `custom.infra-host` 和 `custom.local-service-host`：

```yaml
custom:
  infra-host: <INFRA_HOST>
  infra-nacos-addr: ${custom.infra-host}:8848
  infra-postgresql-addr: ${custom.infra-host}:<POSTGRESQL_PORT>
  infra-redis-addr: ${custom.infra-host}:6379
  infra-seata-addr: ${custom.infra-host}:8091
  infra-elasticsearch-addr: ${custom.infra-host}:9200
  infra-elasticsearch-uri: http://${custom.infra-host}:9200
  infra-kibana-url: http://${custom.infra-host}:5601
  local-service-host: <LOCAL_SERVICE_HOST>
```

其他 Nacos 配置只引用公共变量，不直接写裸 IP：

中间件地址只由最终发布的个人 Nacos 配置契约提供，不恢复已退役执行器的回调配置。

`application-prod.yml` 的 `custom.nacos-ip` 是读取远程配置前必须先使用的启动入口，不能依赖 `reuse-configuration.yaml`。

## 普通开发启动

缺省 profile 是 `prod`，直接启动就行：`application-prod.yml` 里写着连 Nacos 的地址、命名空间、账号与口令缺省值，连的是现在唯一的一套环境 `github-dev`。IDE 的 working directory、`./gradlew bootRun` 和 `java -jar build/libs/user.jar` 的当前目录都用本仓库根目录。

要连别处时用进程环境变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 覆盖缺省值，本机、服务器、容器与 Kubernetes 都一样，不再建私有的 `config/application-*.yml`。变量设成空串不算没提供，不报错、也不用缺省值，Nacos 客户端把空地址回落到 `127.0.0.1:8848`、把空命名空间当成 public，所以不要留空的键。控制台使用 `18080`，客户端/SDK 使用 `8848`，SDK gRPC 连接使用 `9848`，不能把控制台端口当客户端地址。

灰度实例用 `APP_ENV=prod,canary` 启动：注册名变成 `user-canary-<标签>`，没带有效灰度凭据的请求一律拒绝。谁走灰度由 Nacos `canary.yaml` 的名单与比例决定，怎么开关、代码要守什么见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。

除了引导配置里这一组 Nacos 连接（本仓库公开，靠这台 Nacos 只在内网可达），别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret）。完整约定见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`。

## 前端跨域

本地 `admin-web` 直接请求 `http://localhost:7500`，不走 Umi dev proxy。后端通过 `com.kellen.config.CorsConfig` 注册最高优先级 `CorsFilter`，确保浏览器 `OPTIONS` 预检先于 Spring Security 通过。

默认允许来源：

```text
http://localhost:8000
http://127.0.0.1:8000
```

后续切换前端域名时，统一修改配置项：

```yaml
app:
  cors:
    allowed-origins:
      - http://localhost:8000
      - http://127.0.0.1:8000
```

## 接口文档

OpenAPI 原始文档地址：

```text
http://127.0.0.1:7500/v3/api-docs
```

第三方文档 UI 已移除，服务只保留标准 OpenAPI3 `/v3/api-docs`。调试需要鉴权的接口时，把 Keycloak 签发的访问令牌（受众含 `github-api`）写入 `Authorization: Bearer <访问令牌>`；经网关调试时先在浏览器登录，网关会话代为带上令牌（写请求要带 CSRF 头）。当前 OpenAPI 已声明 Bearer JWT 安全方案。

这样 OpenAPI 文档会展示业务名称，避免出现 `auth-user-controller`、`list_1`、`save_1` 等默认名称。

## 管理接口

管理接口按业务资源拆分 Controller：

| Controller | 地址 |
| --- | --- |
| `AuthCodeController` | `/auth/manage/codes` |
| `AuthTenantController` | `/auth/manage/tenants` |
| `AuthDeptController` | `/auth/manage/depts` |
| `AuthUserController` | `/auth/manage/users` |
| `AuthRoleController` | `/auth/manage/roles` |
| `AuthResourceController` | `/auth/manage/resources` |
| `AuthGrantController` | `/auth/manage/users/{userId}/roles`、`/auth/manage/roles/{roleId}/resources`、`/auth/manage/roles/{roleId}/data-scope-depts` |

授权关系接口：

| 方法 | 地址 | 说明 |
| --- | --- | --- |
| `POST` | `/auth/manage/users/{userId}/roles` | 绑定用户角色 |
| `GET` | `/auth/manage/users/{userId}/roles` | 查询用户已绑定角色 ID 列表 |
| `PUT` | `/auth/manage/users/{userId}/roles` | 按完整角色 ID 列表同步用户角色 |
| `POST` | `/auth/manage/roles/{roleId}/resources` | 追加绑定单个角色资源 |
| `GET` | `/auth/manage/roles/{roleId}/resources` | 查询角色已绑定资源 ID 列表 |
| `PUT` | `/auth/manage/roles/{roleId}/resources` | 按完整资源 ID 列表同步角色资源 |
| `GET` | `/auth/manage/roles/{roleId}/data-scope-depts` | 查询角色自定义数据范围部门 ID 列表 |
| `PUT` | `/auth/manage/roles/{roleId}/data-scope-depts` | 按完整部门 ID 列表同步角色自定义数据范围 |

租户、部门、用户、角色、权限资源维护接口均提供：

| 方法 | 地址 | 说明 |
| --- | --- | --- |
| `GET` | 当前资源地址 `/options` | 非分页轻量选择项列表，使用 `*Query` 承接查询条件，用于下拉、树、授权回显 |
| `GET` | 当前资源地址 | 分页查询，使用 URL 参数 `current` 和 `size` |
| `POST` | 当前资源地址 | 新增，使用 `*BO` |
| `PUT` | 当前资源地址 `/{id}` | 修改，路径 `id` 定位资源，租户内资源使用 `*BO.tenantId` 设置租户上下文，并使用 `*BO.version` 触发 MyBatis-Plus 乐观锁 |
| `DELETE` | 当前资源地址 `/{id}` | 逻辑删除，租户内资源使用 `tenantId` 查询参数设置租户上下文 |

集合辅助接口不是每个资源必写；只有页面或业务流程明确需要时才增加，例如：

| 方法 | 地址 | 说明 |
| --- | --- | --- |
| `GET` | 当前资源地址 `/count` | 按查询条件统计数量 |

`options` 表示当前资源的轻量选择项集合，适合下拉框、树选择器、授权回显等场景；如果接口返回完整管理列表，应使用分页 `GET 当前资源地址`，不要滥用 `/options`。

管理接口统一要求：

```java
@PreAuthorize("hasAuthority('user:auth:manage')")
```

编码生成接口：

| 方法 | 地址 | 说明 |
| --- | --- | --- |
| `POST` | `/auth/manage/codes` | 按 `target`、`resourceCategory`、`name` 创建租户、部门、角色或权限资源编码候选 |

编码生成规则统一在后端 `AuthCodeGenerateService` 维护，前端只调用接口，不自行拼接随机编码。当前目标值：

| target | 说明 | 编码形态 |
| --- | --- | --- |
| `TENANT` | 租户编码 | `tenant_<name>_<yyyyMMddHHmmss>_<随机4位>` |
| `DEPT` | 部门编码 | `dept_<name>_<yyyyMMddHHmmss>_<随机4位>` |
| `ROLE` | 角色编码 | `role_<name>_<yyyyMMddHHmmss>_<随机4位>` |
| `RESOURCE` + `FRONTEND` | 前端资源编码 | `menu:<name>:<yyyyMMddHHmmss>_<随机4位>` |
| `RESOURCE` + `BACKEND` | 后端资源编码 | `api:<name>:<yyyyMMddHHmmss>_<随机4位>` |

当前用户资源接口要求：

```java
@PreAuthorize("hasAuthority('user:auth:resources')")
```

## 权限码

当前服务内置后端权限码：

```text
user:auth:resources
user:auth:manage
user:auth:code-generate
user:auth:resource-tree
api:rag
rag:document:manage
rag:retrieval:use
rag:graph:view
rag:graph:manage
```

当前服务内置前端资源码：

```text
menu:tenant
menu:user
menu:role
menu:resource
menu:role:bind-resource
menu:resource:tree
menu:rag
menu:rag:document
menu:rag:graph
```

资源分类：

| 分类 | 说明 |
| --- | --- |
| `FRONTEND` | 前端菜单、页面、按钮 |
| `BACKEND` | 后端接口权限 |

`GET /auth/current/resources` 返回的 `permissions` 用于后端权限判断，`frontendResources` 用于前端展示控制。RAG 增量脚本按每个现有租户创建稳定资源，并只让原本已拥有 `user:auth:manage` 的角色继承 RAG 权限；不依赖环境中的用户、角色或资源主键。

## 数据权限

数据权限由 `utils` 中的 MyBatis-Plus `DataPermissionInterceptor` 统一处理，`user` 服务负责维护登录用户所需的组织和授权数据。

当前模型：

| 表 | 说明 |
| --- | --- |
| `auth_dept` | 租户内部门树；同级按 `sort` 升序（1.5.8 起部门的 VO、BO 带上 `sort`，新建不填取 0、修改不填不变） |
| `auth_user.dept_id` | 用户所属部门 |
| `auth_dept.owner_user_id` | 部门负责人用户 |
| `auth_role.owner_user_id` | 角色负责人用户 |
| `auth_role.dept_id` | 角色归属部门 |
| `auth_role.data_scope` | 角色数据范围 |
| `auth_role_data_scope` | 角色自定义可见部门 |

标准数据范围：

| 值 | 说明 |
| --- | --- |
| `ALL` | 全部数据 |
| `SELF` | 仅本人数据 |
| `DEPT` | 本部门数据 |
| `DEPT_TREE` | 本部门及下级部门数据 |
| `CUSTOM` | 自定义部门数据 |

登录时会把以下字段写入 JWT，并返回给前端：

```text
deptId
dataScope
dataScopeDeptIds
```

网关 Header 透传时也使用同名语义：

```text
X-Dept-Id
X-Data-Scope
X-Data-Scope-Dept-Ids
```

Nacos 数据权限配置示例：

```yaml
security:
  data-permission:
    enabled: true
    default-user-column: owner_user_id
    default-dept-column: dept_id
    table-rules:
      auth_user:
        user-column: id
        dept-column: dept_id
      auth_dept:
        user-column: owner_user_id
        dept-column: id
      auth_role:
        user-column: owner_user_id
        dept-column: dept_id
```

说明：

- `@PreAuthorize` 仍负责接口权限。
- 租户隔离仍由租户插件负责。
- 数据权限只负责同一租户内的数据范围。
- 没有在 `table-rules` 声明的表不会自动追加数据权限条件。
- `auth_user` 的本人数据用用户表 `id` 匹配当前登录用户ID，部门范围用 `dept_id`。
- `auth_dept` 没有 `dept_id` 字段，部门范围用部门表自身 `id` 匹配可见部门ID；本人范围用 `owner_user_id`。
- `auth_role` 使用 `owner_user_id` 匹配本人范围，使用 `dept_id` 匹配部门范围。
- 新业务主表如果需要参与数据权限，默认设计 `owner_user_id` 和 `dept_id`；纯关系表、租户表、权限资源表没有明确负责人过滤语义时不强制添加。

## 代码拆分约定

真实业务代码需要按查询、写入、返回拆分：

| 类型 | 位置 | 职责 |
| --- | --- | --- |
| `*Query` | `entity.query` | 承接列表/分页查询条件 |
| `*BO` | `entity.bo` | 承接新增、修改、删除写入参数 |
| `*VO` | `entity.vo` | 对外返回，不直接返回 Entity |
| `*ServiceQuery` | `service.query` | 拼接公共查询条件、排序、指定字段 |
| `*ServiceResults` | `service.results` | 负责 Entity 转 VO、分页转换、枚举说明补充 |
| `*ServiceImpl` | `service.impl` / `service/impl` | 负责编排业务流程、事务、人工查询条件 |

查询链路统一为：

```java
Entity entity = GeneralConvertor.convertor(query, Entity.class);
QueryWrapper<Entity> queryWrapper = new QueryWrapper<>(entity);
serviceQuery.query(query, queryWrapper);
queryArtificial(query, queryWrapper);
Page<Entity> pageDO = mapper.selectPage(page, queryWrapper);
Page<VO> pageVO = serviceResults.toPageVO(pageDO);
```

## 统一返回

Controller 统一返回 `com.kellen.utils.response.ApiResponse`。

成功返回推荐：

```java
return ApiResponse.success(data);
```

失败返回推荐：

```java
return ApiResponse.fail(returnCode, "稳定错误提示");
```

接口响应字段：

| 字段 | 说明 |
| --- | --- |
| `success` | 是否成功 |
| `code` | 统一错误码 |
| `traceId` | 当前请求的追踪号，没有时不输出 |
| `data` | 业务返回数据 |
| `errorMessage` | 失败时的稳定错误提示 |
| `timestamp` | 服务端响应时间 |

## DDL 和默认数据

PostgreSQL 使用 `postgresql.*` / `postgresql-gray.*` 连接键与 `org.postgresql.Driver`，不回退到旧 MySQL 键。字符字段使用 ICU `fleet_general_ci` 保留常用大小写、重音不敏感的等值、唯一键和 `LIKE` 查询；这不等于完整复刻 MySQL Unicode 权重或尾空格规则，迁移前必须检查唯一键碰撞和尾空格。PG 18 的 nondeterministic collation 支持 `LIKE`，不要将现有查询改成不支持该排序规则的 `ILIKE` 或正则匹配。

真实 PG 结构回归（`PostgresqlSchemaIT`）与 Keycloak 账号同步（`KeycloakAccountIT`）是 `src/integrationTest` 里以 `IT` 结尾的容器测试：CI 用 Testcontainers 起临时 PostgreSQL 18 与 Keycloak 实际执行，每个表结构测试独占随机 schema；本机没有 Docker 时整类跳过。H2 回归不能代替 PostgreSQL 验收。

表结构和默认基础数据只由本服务的 Flyway 迁移维护：

```text
src/main/resources/db/migration/V1__baseline.sql             现有结构快照与默认数据，只在空库执行
src/main/resources/db/migration/V2__drop_ddl_history.sql     删除旧 DDL 方式的执行记录表
src/main/resources/db/migration/V3__rename_audit_columns.sql 审计列按实体基类改名
src/main/resources/db/migration/V4__add_create_dept.sql      租户表新增创建部门列 create_dept
src/main/resources/db/migration/V5__rename_create_by_update_by.sql 审计列 creator/updater 改为 create_by/update_by
src/main/resources/db/migration/V6__keycloak_accounts.sql    auth_user 加 idp_subject、删 password；删自研 OAuth 与第三方认证四张表
src/main/resources/db/migration/V7__rename_sorting_to_sort.sql     排序列 sorting 改名 sort（9 张表）
```

表结构只由本服务 `src/main/resources/db/migration` 的 Flyway 迁移管理；已提交的迁移文件不修改，改结构只新增 `V<下一个>__<说明>.sql`；新库保持空库，由服务首次启动时的 Flyway 建表，不手工执行任何公共脚本。已有的库由 `baseline-on-migrate` 把版本 1 登记为基线、不执行 V1，再执行 V2 起的迁移。Seata AT 的 `undo_log` 在 `V1__baseline.sql` 里；数据源块固定 `spring.datasource.dynamic.seata: true`，不设总开关；建池时 Seata AT 代理就检查该表，utils 在创建任何 Bean 之前先执行 Flyway 迁移，新空库首次启动即建出该表。

排序列改名（第6阶段第三部分，1.5.7）：`V7__rename_sorting_to_sort.sql` 把 9 张表的 `sorting` 改名 `sort`，对应 utils 2.0.9 的 `EntityBase.sort`。Flyway 社区版没有撤销迁移，这次也没有改名前的备份（迁移在服务启动时先执行了），所以回退不靠还原备份，而是反向改名：停掉依赖 utils 2.0.9 的服务；确认 `undo_log` 为空（Seata AT 的回滚镜像记的是列名）；在一个事务里把这 9 张表的 `sort` 改回 `sorting`，并删掉 `flyway_schema_history` 里 V7 这一条（不删的话旧服务照样能启动，但以后重新升级时 V7 不会再跑，新代码就找不到 `sort` 列）；本服务换回 1.5.6、utils 换回 2.0.8，admin-web 同时退回 1.2.3。逐库回退脚本与手册由维护者保存在本机备份目录，不进本仓库。

V1 的种子段仅用 `ON CONFLICT DO NOTHING` 补齐缺失默认租户、角色与权限，不覆盖既有权限、角色数据范围或自定义标签；SHA-256 派生资源 ID 的算法保持不变。

默认数据包含：

- 默认租户：`tenantId = 100`
- 不预置演示部门，后续按个人实际组织创建。
- 不预置管理员或测试人员账号，也不保存固定密码。
- 通用管理员角色：`r_admin_100`，数据范围 `ALL`，没有人员或部门绑定。
- 默认权限资源和授权关系

## 个人数据库初始化边界

迁移保留通用表结构、默认租户 `100`、无人员绑定的管理员角色 `r_admin_100` 及通用权限资源。首次启动不创建管理员、测试用户、测试部门、第二演示租户或任何固定密码；本轮也不自动创建人员账号。后续首次管理员创建必须通过明确授权的独立流程并使用独立强密码。

数据权限测试应使用测试隔离 fixture；不要把演示账号或密码 seed 加进 Flyway 迁移。

## 本地日志

服务日志统一使用 Spring Boot 日志配置和本地文件滚动策略。

公共日志配置在 Nacos：

```text
Data ID: logging.yml
Group: DEFAULT_GROUP
```

当前服务通过 `application.yml` 的 `spring.config.import` 加载该配置。后续微服务统一引入同一个 `logging.yml`，保证日志目录、日志格式和滚动策略一致。

推荐默认日志目录：

```text
${user.home}/logs/${spring.application.name}
```

可通过环境变量覆盖日志目录：

```bash
LOG_PATH=/data/logs
```

日志文件：

| 文件 | 说明 |
| --- | --- |
| `${spring.application.name}.log` | 全量业务日志 |
| `archive/*.log.gz` | 按日期和大小滚动后的历史日志 |

日志路径使用 Java 文件系统兼容写法，默认目录可在 macOS、Linux、Windows 下工作；生产、容器或服务器部署时建议显式设置 `LOG_PATH`。

Nacos `logging.yml` 推荐配置：

```yaml
logging:
  level:
    root: INFO
    com.kellen: INFO
    heartbeat: ERROR
    timer: ERROR
    org.apache.http.impl.conn.Wire: WARN
    org.elasticsearch.client.RestClient: ERROR
    com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor: ERROR
  file:
    name: ${LOG_PATH:${user.home}/logs}/${spring.application.name:${SERVICE_NAME:application}}/${spring.application.name:${SERVICE_NAME:application}}.log
  pattern:
    console: "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level [${spring.application.name:${SERVICE_NAME:application}}] [%thread] [%X{traceId},%X{spanId}] %logger{96} [%line] - %msg%n"
    file: "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level [${spring.application.name:${SERVICE_NAME:application}}] [%thread] [%X{traceId},%X{spanId}] %logger{96} [%line] - %msg%n"
  logback:
    rollingpolicy:
      file-name-pattern: ${LOG_PATH:${user.home}/logs}/${spring.application.name:${SERVICE_NAME:application}}/archive/${spring.application.name:${SERVICE_NAME:application}}.%d{yyyy-MM-dd}.%i.log.gz
      max-file-size: 100MB
      max-history: 30
      total-size-cap: 10GB
```

如果某个服务需要调试业务日志，可以在该服务自己的 `user.yaml` 或对应服务配置中单独覆盖：

```yaml
logging:
  level:
    com.kellen: DEBUG
```

## AI 编码规范

AI 编码规范在：

```text
AGENTS.md
docs/ai-coding
```

`docs/ai-coding` 只放通用编码规范、示例和公共规范归档。当前服务的业务说明以本 README 为准。

## 验证命令

公共依赖是 `com:utils`，版本以 `build.gradle` 为准。Actuator 管理端点使用公共包的独立令牌安全链；`security.actuator.token` 必须从个人 namespace 或环境注入，缺失时仅 health 可访问。业务接口只认 Keycloak 访问令牌，不使用该管理令牌。

```bash
./gradlew clean compileJava test
bash scripts/check-secrets.sh
```

## 服务镜像

`ci.yml` 的 `Service Image` 任务调用 utils 的可复用工作流 `service-image.yml`，把这个仓库构建成镜像，并核对镜像配置、证书能不能并入信任库、应用取不到 Nacos 配置时会不会明确失败。推送到 `main` 才发布到 GHCR（`linux/amd64` 与 `linux/arm64`，带物料清单与签名的来源证明），拉取请求和手动触发不发布。标签、按摘要引用和核对签名的办法见 utils 的 `ops/image/README.md`。

同一个镜像可以部署到任意环境，也能当灰度实例跑（部署时给 `APP_ENV=prod,canary`）。引导配置随 jar 进了镜像，所以镜像里带着连 Nacos 的缺省值，其中有应用账号的口令。部署不靠这些缺省值，`APP_ENV`、`GITHUB_NACOS_*` 等变量都在部署时给：服务器上用 utils 的 `ops/compose/services`，Kubernetes 用 utils 的 `ops/k8s/fleet`。

根目录原来的 `Dockerfile` 与 `deploy.sh` 已删除：前者以 root 运行、基础镜像没有锁定摘要，后者找不到 Gradle 的产物，也不会用 HTTPS 探活。

## 本批可观测性接入

可观测性自服务版本 `1.3.4` 接入（当时公共能力精确消费 `com:utils:1.6.2`，并由公共包传递引入轻量 `com:fleet-observability:0.1.2` 的安全 HTTP 终态事件），当前版本与依赖见文末的版本记录。公共制品先完成 Maven Local 验证，再按对应 main 确定提交发布远端；目标环境的实际采集与全链读回单独验收。九服务共享 `actuator.yaml` 暴露 health/info/prometheus；除 health 外仍要求 `actuatorReq` 运维令牌，空值或错误值失败关闭。`logging.yml` 使用 ECS 固定字段白名单，未知 MDC、原始消息、正文和异常不进入采集结果；OTel agent 标准 `trace_id/span_id` 与业务会话 ID 分开。应用指标带固定 application/environment 标签，禁止动态业务 ID。

Admin/Zipkin 模板与三 profile 的 imports 已退役。服务 JVM 的可选 OTel agent 由统一启动入口负责，不通过全局 JAVA_TOOL_OPTIONS 注入 Gradle 或测试。部署时 Java 指标只由 Micrometer Prometheus 提供，OTEL_METRICS_EXPORTER 与 OTEL_LOGS_EXPORTER 均为 none；监控组件、配置发布和实际采集仍须独立验证。回滚须恢复匹配的制品与配置，先恢复旧 dataId 再回退旧消费者，不能用已删除的配置项假装完成回滚。

个人业务 PostgreSQL 迁移基线服务版本为 `1.3.0`，首版公共库为 `com:utils:1.6.0`（传递安全采集库 `com:fleet-observability:0.1.1`）。版本和本机构建通过不代表目标环境已切库，正式迁移与运行态验收另行记录。

个人 Java 服务已移除 XXL-JOB 依赖、执行器配置与演示任务，不再读取 `xxl-job.yaml`。Conductor OSS 作为 NAS 独立服务通过 REST 接入；当前未接入业务 Java 调度接口，不添加 Java 21 SDK 或虚构任务开关。其他环境仍使用的 NAS 容器不由本次个人源码退役处理。

## PostgreSQL 启动修复补丁

服务补丁版本 `1.3.3` 接入 PostgreSQL/Druid 超时单位修复及事务化、失败即拒绝启动的 DDL 执行（当时公共依赖精确固定 `com:utils:1.6.2`，RPC 契约 `com:rpc-api:1.0.8` 与轻量采集库 `com:fleet-observability:0.1.2` 未变），原定连接 3 秒、读取 30 秒预算保持；当前版本与依赖见文末的版本记录。公共制品、Jar 构建、服务器与 IDEA 原生启动须分别验证，修改依赖不代表目标环境已恢复。

本次公共观测补丁通过 `com:utils:1.6.2` 精确传递 `com:fleet-observability:0.1.2`，修复 Servlet Security 在 ERROR 分派中再次拒绝导致终态缺失的问题；认证和错误响应保持。源码与测试通过后，目标进程和追踪/日志联结仍须单独读回验收。

### 授权关系管理入口的租户边界

`AuthGrantController` 的全部八个 HTTP 入口（用户角色 POST/GET/PUT、角色资源 POST/GET/PUT、角色数据范围部门 GET/PUT）在调用任何授权关系 Service/Mapper 之前先过 `AuthTenantManagementAccess`：当前用户由资源服务器按 Keycloak 访问令牌与业务上下文写入，必须有 `user:auth:manage`；目标租户是自己的活动租户时按既有管理权限操作，跨租户还要求 `ROLE_PLATFORM_SUPER_ADMIN`。BO/query 的 `tenantId` 只表示待授权目标；请求头里的管理员分类与权限一律不认，`X-Tenant-Id` 只用来选择活动租户，能否访问由 user 核对。

角色资源回显只在本次查询内绑定目标租户并清除旧 tenant-ignore 标志，成功、空结果、权限拒绝和 SQL 异常都恢复调用前的租户与 ignore 标志；普通 Mapper 仍要求租户。

`AuthRoleResourceTenantHttpIntegrationTest` 走真实 HTTP 与资源服务器链：测试解码器给出带 `user_id` 的令牌，业务上下文由 user 自己的提供方按 H2 数据计算，经 utils 的令牌转换、缓存与授权判断。逐入口验证租户管理员跨租户（含伪造头）、无管理权限、未登录、停用、归属租户停用以及业务上下文取不到（503）时都不执行授权关系 SQL，三张关系表的完整行保持不变；同租户与平台跨租户读写正向保持。访问令牌的撤销由 Keycloak 负责（短时效访问令牌加会话注销），资源服务器不查撤销名单。H2 不替代 PostgreSQL ICU 与实际部署验收。

### 账号已创建事件（1.4.5）

`POST /auth/manage/users` 新建账号、插入用户与租户关联后，`UserAccountEventProducer` 经 utils 的 `MqTemplate.sendAfterCommit` 在事务提交后发 `com.kellen.rpc.user.event.UserAccountCreatedEvent`（事件 ID、发生时刻、租户 ID、用户 ID、用户名与昵称，消息 key 为事件 ID）；同租户同用户名已存在时直接返回、不发。事务回滚不发，提交后发送失败只记日志、不影响建账号。主题读 Nacos `user-spring.yaml` 的 `fleet.mq.topic.user-account-created`，RocketMQ 地址、生产者组与账号也在该文件（见 utils 的消息队列规范 `docs/ai-coding/MQ_SPEC.md`）。message 收到后给新用户发欢迎站内信。依赖当时升级为 `com:utils:1.7.2`、`com:rpc-api:1.1.0`（第5阶段起为 2.0.0）。

### RocketMQ 客户端版本锁定（1.4.6）

`build.gradle` 照 Nacos、Seata 的写法把 `rocketmq-client`、`rocketmq-remoting`、`rocketmq-common` 锁到 `5.5.1`（与 NAS 上 5.5 服务端同一版本线）。Spring Cloud Alibaba 的 BOM 会把客户端管成 5.3.1，而 utils 排除了只发到 5.3.2 的 rocketmq-acl，5.3.1 里没有 ACL 签名类 `AclClientRPCHook`，配了 RocketMQ 账号的生产者建不起来，1.4.5 因此启动失败。`RocketMqClientCompatibilityTest` 锁住这一点。

### Keycloak 账号与资源服务器（1.5.0）

第5阶段（设计见 kellen-workspace 的 `docs/superpowers/specs/2026-11-20-phase5-keycloak-design.md`）：登录、口令与令牌交给 Keycloak，user 改为资源服务器加账号同步，依赖升级为 `com:utils:2.0.0`、`com:rpc-api:2.0.0`（两者都删除了自签 JWT 与旧认证契约）。

- 删除（不留兼容层）：登录、刷新、注销会话，第三方 HMAC 会话与开放接口签名校验，`/oauth2/*` 与发现文档，OAuth 客户端管理接口，令牌生命周期与第三方认证服务，`AuthSessionRpcService`、`AuthIdentityRpcService`、`AuthOpenApiRpcService` 三个 Dubbo 提供方；`/auth/tenants` 只给旧登录页用，一并删除。
- 新增：Dubbo 提供方 `SecurityContextRpcService`；Keycloak 账号同步与业务上下文缓存失效（见「认证与授权」）。
- Flyway V6：`auth_user` 加 `idp_subject`（Keycloak 用户 ID，唯一），删 `password`；删 `auth_oauth_client`、`auth_external_client`、`auth_external_identity`、`auth_external_signature_nonce`。迁移前用 `nas_pg.py backup` 备份 user 库；在副本库上核对过迁移后各业务表行数不变。已有账号的 Keycloak 账号由第5阶段切换时的账号迁移脚本建立并回填 `idp_subject`。
- 配置：资源服务器与 `keycloak-admin` 客户端注册在 Nacos `user-spring.yaml`（Keycloak 地址与客户端密钥是运行时占位符）；三套 profile 不再导入 `security-jwt.yaml`。
- 测试：`KeycloakAccountClientTest`（MockWebServer 模拟 Admin REST，版本跟随 Spring Cloud BOM 管理的 OkHttp）、`AuthUserServiceImplKeycloakTest`、`SecurityContextRpcServiceImplTest`、`AuthSecurityContextInvalidationTest`、`OldAuthEndpointsRemovedTest`、`PostgresqlSchemaIT`（V6）与 `KeycloakAccountIT`（1.7.1 起在 CI 起的临时 Keycloak 上运行）。

### 角色编码保留名与取令牌超时（1.5.2）

- 角色编码不能用管理员分类的保留名（`PLATFORM_SUPER_ADMIN`、`TENANT_ADMIN`，忽略大小写与首尾空白）：业务上下文把角色拼成 `ROLE_<角色编码>`、把管理员分类拼成 `ROLE_<分类>`，重名会让租户管理员建一个这样的角色授给自己，就带上 `ROLE_PLATFORM_SUPER_ADMIN`（user 的跨租户管理与 ai 的平台控制面都按它判）。建角色、改角色时拒绝（`A0400`）；库里残留的重名角色在拼权限时跳过并记警告。做法同 RuoYi-Vue-Plus 的 `checkRoleAllowed`、芋道的 `validateRoleDuplicate`（不允许新角色用内置管理员标识）。2026-11-21 只读核对 `github_dev_user` 的 9 个角色，没有重名。
- 依赖升到 `com:utils:2.0.1`：取 Keycloak 管理令牌（客户端凭证）访问令牌端点有连接 5 秒、读取 10 秒超时，Keycloak 卡住时账号同步按失败处理，不再无限等待。
- 测试：`AuthRoleServiceImplReservedCodeTest`（建、改角色的保留名，先失败后通过）、`SecurityContextRpcServiceImplTest.roleCodeNamedAfterAnAdminTypeNeverGrantsThatRole`（库里已有的重名角色不给角色）。

### Nacos 账号不带默认值（1.5.3）

- 去掉 dev、test、prod 三套配置里 Nacos 账号与口令的默认值（原为 `nacos`，即 Nacos 管理员账号）：`custom.nacos-username`、`custom.nacos-password` 只引用 `GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`，缺值时启动即失败，不再静默以管理员登录（CWE-1392 默认凭据）；值由私有环境提供（IDEA 的 env 文件、Jar 的 application.properties 或容器同名环境变量）。

### utils 2.0.6（1.5.4）

- 依赖从 `com:utils:2.0.1` 升到 `2.0.6`：业务上下文的 Dubbo 引用改为独立自动配置、启动时不初始化（2.0.4、2.0.5；user 本地提供实现，原先就不受影响），受保护资源元数据声明授权服务器（2.0.3），没配受众时只收 `github-api`（2.0.6）。本服务代码不变；此前 Jar 打的仍是 2.0.1，与链路验证所用的 utils 源码不一致，这次对齐。

### 业务上下文带 Keycloak 用户 ID，账号同步按 Saga 补偿（1.5.6）

- 业务上下文的结果带上该用户关联的 Keycloak 用户 ID（`idpSubject`），各服务的资源服务器（utils 2.0.8）核对它等于访问令牌的 `sub`，不一致回 403「登录身份与账号不一致」（OIDC Core §5.7：iss + sub 才是用户的稳定标识，防止另建 Keycloak 账号把 `user_id` 属性写成别人的）。还没关联 Keycloak 用户的账号按账号未开通返回，令牌有效时 403。上线前核对过开发库：在用的 7 个账号都已关联。
- 改账号时，能撤回的 Keycloak 改动（资料、启停）先做并登记回滚补偿，重置口令放在最后：改资料失败时不会先把口令换掉；重置口令失败（如不满足口令策略）时本地回滚，已写进 Keycloak 的资料与启停改回原样。
- 删账号时事务里先停用 Keycloak 账号，本地回滚就按原状态恢复；本地提交之后才删除，删除失败只记日志（账号已停用、登录不了），不把已提交的删除报成失败。原先在事务里直接删除，本地之后回滚会留下删不回来的 Keycloak 账号。
- 依据：Saga（Garcia-Molina & Salem 1987；Richardson《Microservices Patterns》第 4 章：可补偿步骤在前，撤不回的枢轴步骤在后）。

### 停用的角色与资源不给权限，管理接口只管活动租户（1.5.5）

- 第 5 阶段最终复核的两项（Important 3、4），都是第 5 阶段前就有的逻辑。
- 业务上下文与当前菜单只算启用的角色与资源：停用的角色不给 `ROLE_`、它的权限码与数据范围；停用的资源不给权限码，也不出现在菜单里（芋道 `getEnableUserRoleListByUserIdFromCache` 与 `filterDisableMenus`，RuoYi 系按角色、菜单状态过滤）。
- 用户、角色、部门、资源四个管理接口带的 `tenantId` 只能是调用方的活动租户，平台超级管理员可点名任一租户；越界在任何查询之前回 403（`AuthTenantManagementAccess.requireTenant`，规则在 utils 2.0.7 的 `TenantBoundary`，做法同芋道 `TenantSecurityWebFilter`）。原先管理员带别的租户的 `tenantId` 就能查改那个租户的数据，包括经 Keycloak 重置别的租户账号的口令。
- 建、改用户时，非平台超级管理员只能把账号关联到自己管得了的租户；该用户在别的租户的关联原样保留，跨租户关联只由平台超级管理员维护。
- 租户表是平台级数据：增删改只给平台超级管理员，其余用户的租户列表只返回自己的活动租户，点名别的租户回 403。

### 排序字段 sorting 改名 sort（1.5.7）

- 依赖升到 `com:utils:2.0.9`（第6阶段第三部分，不兼容）：实体基类的排序字段 `sorting` 改名 `sort`，V7 把 9 张表的 `sorting` 列改名 `sort`（列注释、默认值与数据随列保留，无相关索引）。租户、部门、角色、资源默认按 `sort` 排，用户仍按用户名排；查询白名单换成 `sort`，旧名 `sorting` 不在白名单里，回落到默认排序。VO、BO、编码规范与示例同步改名。迁移与回退见上文表结构一节的“排序列改名”。

### 部门的 VO、BO 带上 sort（1.5.8）

- 部门表一直有 `sort` 列，部门查询也默认按它升序，但 `AuthDeptVO`、`AuthDeptBO` 没有这个字段：前端显示的排序恒为空，填了提交也被丢。现在两者都带上 `sort`，新建与修改照存，部门列表（含 `/auth/manage/depts/options`）按 `sort` 升序给出；新建不填取列默认值 0，修改不填保持原值。不需要迁移。

### utils 2.1.0（1.5.9）

- 依赖升到 `com:utils:2.1.0`（修 C0110）：其他服务的资源服务器经 Dubbo 向 user 取业务上下文时，请求还没到 user 的失败（Triple 连接断开待重连、没有可用提供方）按指数退避加抖动重试，不再第一次就回 503。user 自己取业务上下文走本地实现，不受影响；接口、配置与 Dubbo 引用不变。

### 声明幂等的 Dubbo 方法，升 utils 2.1.1（1.6.0）

- `SecurityContextRpcService.resolve` 与 `UserRpcService.getUserById` 只读、不改任何状态，在 `@DubboService` 上声明 `idempotent=true`；utils 2.1.1 起的调用端统一重试据此在请求发出后的连接类失败时也重试它们（请求没发出的失败对所有方法都在超时内退避重试）。测试 `DubboIdempotentDeclarationTest` 锁定声明与方法名。

### utils 2.1.2（1.6.1）

- 依赖升到 `com:utils:2.1.2`：关掉 Dubbo 自带的 Spring Security 认证传递，调用方的认证对象与访问令牌不再随 Dubbo 调用传到 user，user 作为提供方也不再为它记 Jackson 白名单告警（错误码 0-23）；灰度授权在认证之前写入，认证阶段的 Dubbo 调用按灰度路由；业务上下文缓存按灰度和稳定分开，user 的灰度实例上没带有效授权的请求不经过缓存，灰度代码算出的结果不会记进稳定一路。本服务代码不变。

### utils 2.1.3（1.6.2）

- 依赖升到 `com:utils:2.1.3`：加服务身份与 Dubbo mTLS（设计第一期），缺省 `off`、行为与 2.1.2 相同。Nacos 分组 `FLEET_SECURITY` 的策略改成 `permissive` 或 `strict` 并重启后，本服务用 OpenBao 签发的证书（`spiffe://github-dev/user`，24 小时，到期前自动续期）与其他服务做双向 TLS，提供方按策略里的调用方名单放行；私有目录、OpenBao 地址、信任包指纹三个值走 OS 环境变量（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_OPENBAO_URI`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`，见 kellen-workspace `docs/service-environment.md`）。本服务代码不变。

### utils 2.1.4（1.6.3）

- 依赖升到 `com:utils:2.1.4`：修 2.1.3 在 `permissive`、`strict` 下拒掉 Dubbo 自己取提供方元数据的调用：元数据引用不带过滤器链，建流时线程上没有期望，2.1.3 按“没有期望”拒绝；2.1.4 起按这次调用自带的接口名用同一规则求期望（框架接口接受信任域内任意身份）。本服务代码不变。

### utils 2.1.5（1.6.4）

- 依赖升到 `com:utils:2.1.5`：收掉服务身份第一期补审的问题：启动模式不是 `off` 时，服务或引用最终的 filter 配置去掉了身份过滤器就启动失败；不经过滤器链的调用只认 Dubbo 取元数据的 `MetadataService`、`MetadataServiceV2`，其余按“没有期望”拒绝；推送的安全策略按 SPIFFE ID 校验，写错不再中断配置刷新，启动时策略不合法直接启动失败；续期遇到虚拟机错误先记 ERROR，OpenBao 客户端的 HTTP 调试日志会带出凭据时记 WARN。本服务代码不变。

### utils 2.1.6（1.6.5）

- 依赖升到 `com:utils:2.1.6`：修 2.1.5 的回归：2.1.5 的身份过滤器守卫把 Dubbo 自己在内部模块导出的 `MetadataService`、`MetadataServiceV2`（Dubbo 固定 `filter=-default`）也拦下了，提供方不导出元数据服务，消费方本地元数据缓存未命中时找不到服务；2.1.6 起守卫只放过内部模块里这两个接口，业务模块里的同名接口与 Dubbo 其他内部服务照常核对。本服务代码不变。

### utils 2.1.7（1.6.6）

- 依赖升到 `com:utils:2.1.7`：收掉服务身份第一期推迟的 7 条小问题：建流时连接未就绪（取不到连接、握手没在本次调用剩余时间内完成、握手途中断开）不再算身份拒绝，标“未发出”交给统一重试；injvm 调用按本地放行，引用不是 Triple 协议族（tri、grpc）的远程协议两种模式都拒绝，没写协议的引用限定为 tri,grpc；身份文件换证书刷盘，启动时私钥与证书不配对用 AppRole 重新取证；运行中改用 AppRole 时先核对信任包指纹；换证书刷新连接时保住并发的断线重连。本服务代码不变。

### utils 2.2.2（1.6.7）

- 依赖升到 `com:utils:2.2.4`（服务身份第二期：内部 HTTP mTLS）：本服务代码不变。Nacos `FLEET_SECURITY` 策略里 `fleet.security.http.mode` 不是 `off` 时，HTTP 端口（含 Actuator）改 HTTPS、出示本服务证书、要客户端证书但不强制（`client-auth: want`），按策略表的 HTTP 部分核对调用方的 SPIFFE 身份：permissive 只记“本该拒绝”，strict 回 403；原有的访问令牌与运维令牌照旧。启动模式按 JVM 锁定，启动时 off 的 JVM 一直是明文；信任域改读共用键 `fleet.security.trust-domain`。CI 固定到 utils 发布提交 fbe4f86。utils 2.2.2 起身份过滤器挂到每一条安全链，HTTP 启动模式不是 off 时有链缺它就启动失败；内部 HTTP 客户端在 TLS 模式下不按注册中心元数据退回明文。

### utils 2.2.5（1.6.8）

- 依赖升到 `com:utils:2.2.5`（服务身份第三期：用户上下文令牌）：新增事务令牌服务（`/internal/tts/token`、`/internal/tts/jwks`）与签名钥（OpenBao Transit），新增签名的业务上下文接口 `UserContextRpcService#current()`；user 自己的请求在本地计算业务上下文，用户上下文模式不是 `off` 时签名后缓存；`getUserById` 在线程上有用户上下文时核对租户，strict 拒绝、permissive 只记。修 `findResourcesByUserId` 在外层查询范围里调用时清掉外层的数据权限忽略标记、随后的角色查询被线程上用户的数据权限过滤而缺角色。用户上下文模式缺省 `off`，取业务上下文的方式与 1.6.7 相同；改成 permissive 或 strict 要先把 rpc 与 http 都定为 strict。本地灰度的 `rpc-sources` 加 `UserContextRpcService`。测试新增 utils 与 fleet-identity 的 test-fixtures 依赖。CI 固定到 utils 发布提交 a1acfe7。

### utils 2.2.6（1.6.9）

- 依赖升到 `com:utils:2.2.6`（服务身份第三期终审修复）：本服务代码不变。取不到事务令牌的公钥集合时，验证报暂不可用（strict 回 503），不再记成令牌无效；沿用入站事务令牌、请求又没带租户头时，按令牌里的租户取业务上下文。utils 另加告警 `FleetTxnTokenIssuanceUnavailable`：本服务的令牌端点签不出事务令牌时，故障持续期间一直触发。回滚：退回 1.6.8。

### utils 2.3.0（1.7.0）

- 依赖升到 `com:utils:2.3.0`、`com:fleet-identity:1.1.0`（测试夹具），Spring Boot 升到 `4.1.3`、Spring Cloud 升到 `2025.1.5`（4.0.x 的免费支持 2026-12-31 结束）：本服务代码不变。fleet-identity 1.1.0 只为发布 POM 换基线，class 与 1.0.3 相同。回滚：退回 `1.6.9`（Boot 4.0.9、utils 2.2.6）。

### 容器集成测试与 utils 2.4.0（1.7.1）

- 依赖升到 `com:utils:2.4.0`（S3 兼容存储改用 AWS SDK v2、删除 MinIO，本服务不用对象存储）、`com:fleet-identity:1.1.1`（只改测试夹具）：生产代码、接口与配置不变。测试支撑用 `com:fleet-test-support:1.0.1`，它的测试域与线上一样允许改用户名。
- 表结构与 Keycloak 账号同步两类测试移到 `src/integrationTest`，改由 CI 起临时 PostgreSQL 18 与 Keycloak 容器，不再需要 NAS 上的测试库、测试域和 `FLEET_PG_TEST`、`FLEET_KC_TEST` 开头的环境变量；CI 逐类核对实际执行数，有跳过就失败。单元测试与容器测试共用的实体清单放在 `src/testFixtures`。
- 回滚：退回 `1.7.0`（utils 2.3.0、fleet-identity 1.1.0），没有数据库变更。

### 服务间熔断与 utils 2.5.0（1.7.2）

服务间熔断限流（kellen-workspace 的设计稿 `docs/superpowers/specs/2026-12-15-service-resilience-design.md`，计划 Task 17）：user 调 Keycloak 管理接口、取 Keycloak 元数据与公钥、调 OpenBao 签名和借数据库连接，每一次都有超时，对方卡住时到点失败；例外和要留意的地方见本节末尾的“已知边界”。

- 依赖升到 `com:utils:2.5.0`、`com:fleet-identity:1.2.0`（测试夹具），测试支撑升到 `com:fleet-test-support:1.1.0`；CI 固定到 utils 发布提交 3096526。
- Keycloak 管理接口（账号同步）：连接 2 秒、读 5 秒（原为写死的 5 秒、10 秒），可用 `fleet.keycloak.admin.connect-timeout`、`fleet.keycloak.admin.read-timeout` 改，必须大于 0（写 0 或负数启动失败，留空按缺省）。读超时管整次请求，管理接口不答或一点一点吐字节，到点都按现有的“账号同步到 Keycloak 失败”处理。
- 令牌端点校验主体令牌：取 Keycloak 元数据与公钥同资源服务器按 `fleet.security.oauth2.jwk-set.*` 限时（连接 2 秒、整次请求 5 秒；原为库缺省的各 30 秒、按每次读计时），到点按现有的“暂时取不到”回 503。资源服务器自己取公钥的超时随 utils 2.5.0 生效，本服务不用改。
- OpenBao 签名会话（事务令牌与业务上下文的签名）：连接 1 秒、读 2 秒（两次读之间最多等 2 秒，不是整次时限），随 fleet-identity 1.2.0 生效（`fleet.security.identity.openbao.transit.*`），本服务代码不变。
- 数据库连接池借连接最多等 1 秒（`max-wait`，原 3 秒），比调用方的超时短，提供方先放弃。
- 随 utils 2.5.0 变的：Dubbo 调用方收不到 user 提供方的原异常（例如 strict 下 `getUserById` 的租户不符），只收到 `Internal error processing UserRpcService#getUserById`，原异常记在 user 日志（ERROR，带 trace_id）；`UserContextRpcService` 拒绝时回的 `RpcException` 码与消息不变。熔断与并发上限由 Nacos `traffic-governance.yaml` 的 `fleet.resilience.mode` 控制，没配时是 off。
- 新增和改过的键、缺省值见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`，都在启动时生效，改了重启 user。
- 测试：`KeycloakAccountTimeoutTest`（管理接口不答、一点一点吐，都在读超时放弃；超时取值的校验）、`SubjectTokenValidatorTest` 的六个卡住用例（元数据、公钥各有不答与一点一点吐，配了公钥地址，恢复后不用重启）、`TtsConfigurationTest`（令牌端点用的是配置的公钥超时）。按测试规范不卡耗时上限：只核对不早于读超时放弃（Spring 的 JDK 请求工厂发出请求以后才开始计时，到点由定时线程触发，不会提前）、请求不重发，另设总时限防止挂住；读超时配成比缺省长的 5.5 秒那两例，靠这个下限证明用上了配置的值。
- 已知边界：
  - 取 Keycloak 管理令牌仍按 utils 的 `fleet.security.oauth2.token-endpoint.*`：连接 5 秒、读 10 秒，读按两次读之间计；单条 SQL 最长 30 秒（`application.yml` 的 `socket-timeout`）。两处同设计稿“已知边界”里取访问令牌、单条 SQL 那一条，这次不动：影响是 user 多占一个线程或连接，调用方照样按时放弃。
  - 令牌端点取公钥最长 5 秒，和申请方等事务令牌的 5 秒一样长；服务启动后第一次用到时要先取元数据再取公钥，最长约 10 秒，元数据取不到时同时来的请求排队，一个接一个各等满一次。Keycloak 卡住时申请方先放弃，user 到点回 503，期间多占线程。
  - 账号同步的写请求（建账号、改资料、启停）超时，Keycloak 那边可能已经做了：本地事务回滚，补偿却只在调用成功后才登记，Keycloak 里可能多出账号或改动（再建同名账号报“用户名已存在”），要维护者到 Keycloak 核对。这是原有行为，读超时从 10 秒缩到 5 秒后更容易碰到。
- 回滚：退回 `1.7.1`（utils 2.4.0、fleet-identity 1.1.1），没有数据库变更，Nacos 里多出来的键旧版忽略。按 utils 的回滚顺序，先把 `fleet.resilience.mode` 改回 observe 或 off，再退版本。

### Nacos 地址不带默认值（1.7.3）

- 去掉 dev、test、prod 三套配置里 Nacos 地址的默认值（原为开发环境 Nacos 的私网地址，公开仓库不该带）：`custom.nacos-ip` 先读 `GITHUB_NACOS_DEV_SERVER_ADDR`、再读 `GITHUB_NACOS_SERVER_ADDR`，两者都缺时启动即失败（Nacos 配置解析报 `illegal URI: http://${GITHUB_NACOS_SERVER_ADDR}/…`），不再静默连到写在仓库里的地址；值由私有引导文件 `config/application-dev.*`、托管启动的 application.properties 或同名环境变量提供。
- 另删去 `GlobalExceptionHandler` 类注释的 `@phone` 行；除这行注释外，生产代码与接口不变。
- 回滚：退回 `1.7.2`（熔断限流那一版，仍带默认地址），没有数据库变更。

### 环境由部署时给（1.8.0）

- 三个 profile 的 Nacos 地址只读 `GITHUB_NACOS_SERVER_ADDR`，命名空间（也就是环境名）只读 `GITHUB_NACOS_NAMESPACE`，都不带默认值，仓库里不再写环境名；`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，升级前先把私有引导文件或进程环境里的键名改过来、补上命名空间。同一份制品靠这组变量部署到任意环境：开发机用私有引导文件，服务器与容器用进程环境变量，Kubernetes 用 values 与 Secret。
- `com:utils` 升到 `2.6.0`（`com:fleet-identity` `1.3.0`：可以用 Kubernetes 服务账号令牌向 OpenBao 取证；策略文件可放行没有证书的存活、就绪探针，缺省关），同一版起 Nacos 里的地址与端口只写在共享地址表 `reuse-configuration.yaml` 一份里，换服务器只改它，生产代码与接口不变。
- 回滚：退回 `1.7.3`（utils `2.5.0`、fleet-identity `1.2.0`）并把键名改回去（utils 的配置校验脚本只认新键名，各仓库与 utils 一起退），没有数据库变更。

### Nacos 连接信息写回引导配置（1.8.1）

- Nacos 连接信息写回引导配置（维护者 2026-12-25 定）：dev、test、prod 三个 profile 的 `custom.nacos-ip`、`custom.namespace`、`custom.nacos-username`、`custom.nacos-password` 改成 `${变量:缺省值}`，拉下代码、选好 profile 就能连上，不再靠开发机上的私有文件。每个 profile 只连自己的环境：dev 连 `github-dev`、test 连 `github-test`、prod 连 `github-prod`，账号是该环境的应用账号 `<环境名>-app`；dev 与 test 带口令缺省值，生产环境还没有建、prod 的口令仍由部署给。同名变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 照旧可以覆盖（OS 环境变量优先于私有引导文件，私有引导文件优先于缺省值），服务器、容器与 Kubernetes 的部署方式不变。本仓库公开，写进来的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `1.8.0`（utils 的配置校验脚本只认新写法，各仓库与 utils 一起退），没有数据库变更。

### 跟 utils 2.6.1（1.8.2）

- 跟 `com:utils:2.6.1`（`fleet-identity` 1.3.1）：1.3.0 取证书续期抖动用的随机算法在 `jdk.random` 模块里，只带 JRE 的镜像没有这个模块，服务在容器里一启动就失败；1.3.1 改用 `java.util.Random`。开发机跑完整 JDK，行为不变。镜像由 utils 的可复用流水线构建，见“服务镜像”一节。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `1.8.1`（它做成的 JRE 镜像起不来），没有数据库变更。

### 只有一份环境配置，按规则走灰度（1.9.0）

- 只有一份环境配置，按名单和比例走灰度（维护者 2026-12-26 定；`com:utils` 升到 `2.7.0`）：引导配置只剩 `application.yml` 与 `application-prod.yml`，缺省 profile 就是 `prod`；`application-dev.yml`、`application-test.yml` 删除，再写 `APP_ENV=dev` 或 `test` 会启动失败。连的还是原来 dev 那一套环境，四项缺省值与覆盖用的变量不变；私有引导文件 `config/application-dev.yml` 不再需要，移走。不给 `APP_ENV` 起的是正常实例，灰度实例用 `APP_ENV=prod,canary`；谁走灰度由 Nacos `canary.yaml` 决定，改了不用重启。开发机专用的那一套本机灰度（Nacos `local-canary.yaml`）去掉。本服务代码只跟着 utils 的接口改了一处，行为不变。上线前先发布 Nacos 的 `canary.yaml` 与 `traffic-governance.yaml`。回滚：退回 `1.8.2`，移走的私有引导文件放回去；没有数据库变更。

### 跟 utils 2.7.1，Dubbo 升到 3.3.8（1.9.1）

- 跟 `com:utils:2.7.1`：Dubbo 升到 3.3.8，消费端的 TLS 上下文由 utils 直接交给 Dubbo，两处过渡补丁随之撤掉。本服务代码、接口与配置不变，没有数据库变更；新旧版本能混着跑。回滚：退回 `1.9.0`。

### 跟 utils 2.7.2（1.9.2）

- 跟 `com:utils:2.7.2`：响应已经开始输出以后才出错的，不再当成处理完了：由 utils 自动装上的 `CommittedResponseExceptionResolver` 断开连接、记一条错误，调用方会报错，看得出没收全；对方自己断开的只记 DEBUG。还没开始输出的不变。本服务代码、接口与配置不变，没有数据库变更；新旧版本能混着跑。回滚：退回 `1.9.1`。
