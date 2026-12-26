# AGENTS.md

本文件是 `user` 服务的 AI 编码入口。AI 修改本项目代码前，必须先阅读本文件，再按任务风险阅读 `README.md` 和 `docs/ai-coding` 下的规范。

## Nacos 配置注释要求

- 新增或修改 Nacos 配置、模板、引导配置及渲染/发布工具前，必须阅读 [Nacos 注释与归类规范](docs/ai-coding/NACOS_COMMENT_SPEC.md)。
- 每个 dataId 写明职责、环境归属、消费者；每个可调参数写明用途、必要单位、格式、空值及开关影响。YAML 使用 `#` 注释，渲染结果必须保留说明。
- 注释整理保持键、类型、值、占位符和列表/import 顺序不变；发布前读回权威配置并备份，使用旧版本比对/CAS，发布后逐项读回。真实凭据不得进入 Git 或注释。
- 只处理明确授权的仓库及环境；Yudao 项目排除，不随本规范同步修改。

## Git 分支、完整交付与清理

- 长期分支只保留 `main`（正式主干），禁止 force push 和删除，不再创建 `test`、`preprod`。新任务 fetch 后从最新 `origin/main` 的确定 SHA 建独立短分支，续作可复用已核实归属的本功能分支，保留其他会话与无关 dirty。
- 完整功能包含必要代码、测试、文档、migration、公共契约和依赖。候选按最新 main 加完整功能及必需跨仓配套验证，不逐提交拼装常规交付。
- 完整功能合入 main、远端 refs 和包含关系核实后，清理本次已结束的本地及远端短分支。未合入、用途不明或被其他 worktree 占用的分支不能删；`main` 永久排除在短分支清理外。详情见 `docs/ai-coding/BRANCHING_SPEC.md`。
- Git 分支不自动切换 profile 或触发部署。每个服务只有一份 application-prod.yml，缺省 profile 就是 prod（维护者 2026-12-26 定，不要再加 dev、test）；灰度实例用 APP_ENV=prod,canary，见 utils 的 docs/ai-coding/CANARY_SPEC.md。Nacos 的地址、命名空间、账号、口令写在里面当缺省值（维护者 2026-12-25 定，不要再去掉），同名变量 GITHUB_NACOS_* 或服务根私有的 config/application-prod.yml 可以覆盖；部署另行配置与验收。
- 按风险执行编译、测试、安全专项检查及必要独立验证；Review 是补充，不新增人工代码审批。只按已有用户授权执行提交、推送、合并、tag、制品和部署；纯规范不升业务版本或重复发布 Maven 制品。
- 维护者本人，以及维护者本机用维护者账号运行的 Claude / Codex 会话，可以直接合并到 `main`：合并前本机验证命令全过，合并后看 CI，红了马上修。推送 `main` 后先看有没有 push 触发的 run（`gh run list --workflow CI --branch main --event push --limit 1`），没有就手动执行 `gh workflow run CI --ref main`；确认 run 的 `headSha` 等于推送的提交再读结论。
- 云端会话（`CLAUDE_CODE_REMOTE=true`，或会话里没有本机配置）只推会话分支，由维护者或本机会话合并。其他人的代码走 PR：CI 全绿、维护者审核批准、评审对话解决后再合并。代理不修改 ruleset 与仓库权限，除非用户当场明确要求。

## 项目定位

- 项目名称：`user`
- 项目类型：用户中心、认证、租户、角色、权限、数据范围后端
- 技术栈：Java 21、Spring Boot、Gradle、MyBatis-Plus、Nacos、Dubbo、`com:utils`、`com:rpc-api`
- 项目关系：`user` 与 `message` 是同级独立业务模块，可通过 `../rpc-api` 中的 Dubbo 契约互相调用；两者底层统一依赖同级 `../utils` 公共工具项目
- 同级协作：`../rpc-api` 提供跨服务 RPC 接口和 DTO 契约；`../utils` 提供统一响应、认证上下文、多租户、错误码和公共工具；`../message` 提供消息能力；`../gateway` 负责路由；`../admin-web` 负责后台页面
- 核心风险：Keycloak 账号同步（建改删、启停、临时口令）、访问令牌校验与业务上下文、租户隔离、角色权限、数据范围、用户状态与敏感字段

## 修改前阅读顺序

任何代码修改前必须先阅读：

1. `README.md`：确认当前用户中心职责、接口、默认数据、权限模型和验证命令。
2. `docs/ai-coding/README.md`：确认 AI 编码入口和阅读顺序。
3. `docs/ai-coding/AI_CODING_GUIDE.md`：确认执行步骤、注释规则、测试和安全要求。
4. `docs/ai-coding/AI_DIRECTORY_STRUCTURE_GUIDE.md`：确认 Java 微服务目录、测试、资源、文档和跨项目边界。
5. `docs/ai-coding/AI_COMMENT_STYLE_GUIDE.md`：确认注释规范、自解释优先、禁止注释掉死代码和排版要求。
6. `docs/ai-coding/AI_DESIGN_PATTERN_GUIDE.md`：确认用户中心分层、Service、Mapper、Strategy、State 等设计模式边界。
7. `docs/ai-coding/BRANCHING_SPEC.md`：确认分支命名、短分支生命周期、release/hotfix、tag 和清理规则。
8. `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`：确认环境、Nacos namespace、Java profile 和前端边界。
9. `docs/ai-coding/VERSIONING_SPEC.md`：确认 `group = 'com'`、`version = '1.0.0'`、补丁递增和消费者同步规则。
10. `docs/ai-coding/RPC_API_CODING_SPEC.md`：涉及 Dubbo RPC provider、consumer、接口或 DTO 时必须阅读。
11. `docs/ai-coding/TESTING_SPEC.md`：确认业务模块 SpringBootTest、真实 HTTP 集成测试、测试库和 AssertJ 边界。
12. `docs/ai-coding/PROJECT_CODING_SPEC.md`：确认微服务分层、RESTful、权限、多租户、数据权限和 DDL 规范。
13. `docs/ai-coding/AI_ENGINEERING_GUARDRAILS.md`：确认风险分级、Definition of Done 和交付门禁。
14. `docs/ai-coding/SECURITY_CODING_SPEC.md`：涉及认证、权限、数据隔离、敏感字段、SQL、上传下载或测试安全时必须阅读。
15. `docs/ai-coding/UTILS_PUBLIC_SPEC.md`：涉及公共规范、错误码、数据库、乐观锁或 `utils` 能力时阅读。
16. `docs/ai-coding/NACOS_CONFIG_SPEC.md`：修改 Nacos 配置中心、共享 dataId 或 `application.yml` import 前必读。

## 项目边界

- 个人公共库只用 `com:utils`（版本以 `build.gradle` 为准）与 `com:rpc-api:2.0.0`；公司库保留 `com.kellen:utils` 与 `com.kellen:rpc-api`。双方共用同一阿里云私有 Maven 地址，沿用各自 group 坐标隔离，不改 Java package，也不迁移到另一仓库或 GitHub Packages。

- `user` 负责账号（经 Keycloak Admin REST API 同步登录账号）、业务上下文提供方（签名的 `UserContextRpcService`；旧接口 `SecurityContextRpcService` 只在用户上下文模式 `off` 时用）、事务令牌服务（`/internal/tts/**`）、租户、用户、角色、权限资源、角色资源绑定、用户角色绑定和数据范围。
- 登录、口令、令牌签发与注销由 Keycloak 负责（`github-dev` 域，Terraform 在 `../utils/ops/keycloak/terraform`）；不在 user 里恢复自签 JWT、登录会话、OAuth 授权服务器或第三方签名接口。服务接入、受众、机器令牌与令牌交换按 `../utils/docs/ai-coding/AUTH_SPEC.md`。
- 管理接口（用户、角色、部门、资源、授权关系）带的 `tenantId` 必须先过 `AuthTenantManagementAccess.requireTenant`：只能是调用方的活动租户，平台超级管理员除外（utils `TenantBoundary`）；不得用请求里的租户直接设置 `TenantContextHolder`。租户表的增删改只给平台超级管理员。非平台超级管理员不能把账号关联到管理不了的租户，也不动它在别的租户的关联。
- 业务上下文与菜单只算启用（`state` 为启用）的角色与资源；停用即不再给权限码、角色与数据范围。
- 业务上下文加载成功的结果必须带 `idpSubject`（该用户关联的 Keycloak 用户 ID，即访问令牌的 `sub`），资源服务器据此核对令牌（OIDC Core §5.7）；还没关联 Keycloak 用户的账号按 `USER_NOT_FOUND`（账号未开通）返回。
- Keycloak 账号同步与本地库写不进同一个事务，按 Saga 排步骤：能撤回的改动（建账号、改资料、启停）先做并登记本地回滚时的补偿；撤不回的排在最后——重置口令放在能撤回的改动之后，删账号在事务里先停用、本地提交之后再删。补偿或提交后删除失败只记日志（动作与 Keycloak 用户 ID，不记口令），由维护者核对。
- 角色编码不能用管理员分类的保留名（`PLATFORM_SUPER_ADMIN`、`TENANT_ADMIN`，忽略大小写）：业务上下文的 `ROLE_<角色编码>` 与 `ROLE_<管理员分类>` 同一命名空间，重名等于冒充管理员；建、改角色时拒绝，拼权限时跳过残留的重名角色。
- 用户、授权关系、角色、权限资源、部门或租户的写操作，必须经 `AuthSecurityContextInvalidator` 让受影响用户的业务上下文换版本（事务提交后生效）。
- 新增认证、租户、角色权限、数据范围、编码生成或跨服务 API 能力时，必须优先沿用 `docs/ai-coding/AI_DESIGN_PATTERN_GUIDE.md` 中的 Service Layer、Mapper、Strategy、State、Adapter 等项目适用模式。
- 新增业务表必须按 `docs/ai-coding/PROJECT_CODING_SPEC.md` 补齐公共列（实体继承 `AuthEntity`，即 `TenantEntityBase` 加认证用的 `type`、`state` 枚举）；`version` 只做乐观锁，业务版本使用 `*_version` 命名。
- 认证、租户、用户上下文必须复用 `../utils` 当前公共能力，不恢复旧 token 用户对象或旧响应结构。
- 与 `message` 等业务模块互调时走 `../rpc-api` 中的 RPC 契约，不直接复制对方业务代码、接口或 DTO。
- `gateway` 只转发请求，不做业务级鉴权；`admin-web` 只展示和调用接口，不能替代后端权限校验。
- 新增本服务 OpenAPI 入口、调整服务前缀，或新增同级 Java 微服务需要接入网关时，必须同步检查 `../gateway` 的 Nacos `gateway-spring.yaml`；需要聚合到 Swagger UI 的服务要补业务路由和 `springdoc.swagger-ui.urls`，并验证对应网关文档路径与 `/swagger-ui/index.html`。
- 权限资源、角色绑定、用户状态、租户切换和数据范围变更必须可审计、可回滚、可测试。
- 不允许在 `user` 根目录嵌套 `utils`、`message`、`gateway`、`admin-web`、`ai` 等项目副本；需要改同级项目时切换到真实同级仓库。

## AI 工程门禁

- Keycloak 账号同步、资源服务器与业务上下文、租户切换、用户禁用、角色权限、数据范围、临时口令和敏感字段相关改动默认高风险。
- 新增或修改功能前，必须按 `AI_AUTOMATION_WORKFLOW.md` 整理需求说明、验收标准和开发手册。
- 完成后必须按 `docs/ai-coding/AI_ENGINEERING_GUARDRAILS.md` 做风险分级、Definition of Done、测试证据、安全检查、风险和回滚说明。
- 涉及权限、租户、数据范围或认证状态时，必须补充越权、无权限、租户不匹配、目标不存在和重复提交验证。
- 测试分层按 `docs/ai-coding/TESTING_SPEC.md` 执行；核心业务不能只靠 mock 或纯对象 `assertThat`，必须补 Spring Boot 级别测试。
- 测试必须稳定可重复，按 `docs/ai-coding/TESTING_SPEC.md`「测试稳定性」：不依赖时序、连接复用或执行顺序；偶发失败按缺陷处理，不用重试、跳过或删除测试掩盖。

## 多智能体协作规则

- 子智能体可以并行分析 Controller、Service、Mapper、DDL、admin-web 调用、gateway 路由、message API 契约和 utils 公共能力。
- 不允许多个 worker 同时修改同一认证链路、权限模型、数据范围逻辑、DDL 脚本或 `utils` 公共 API。
- 表结构只由本服务 `src/main/resources/db/migration` 的 Flyway 迁移管理；已提交的迁移文件不修改，改结构只新增 `V<下一个>__<说明>.sql`；新库保持空库，由服务首次启动时的 Flyway 建表，不手工执行任何公共脚本。Seata AT 的 `undo_log` 在 `V1__baseline.sql` 里；数据源块固定 `spring.datasource.dynamic.seata: true`，不设总开关；建池时 Seata AT 代理就检查该表，utils 在创建任何 Bean 之前先执行 Flyway 迁移，新空库首次启动即建出该表。
- 最终认证边界、权限模型、租户隔离和测试结论必须由主智能体统一判断。

## 验证命令

按风险选择验证：

```bash
./gradlew clean compileJava -x test
./gradlew test
bash scripts/check-secrets.sh
```

涉及 `rpc-api` 契约、`utils` 版本、认证上下文、统一响应、租户或公共异常时，还需要先在同级 `../rpc-api` / `../utils` 发布 Maven Local，再验证 `user` 编译结果。

## 禁止事项

- 禁止信任前端传入的当前用户、租户、角色、权限、数据范围和用户状态字段。
- 禁止在普通接口返回密码、token、密钥、完整手机号、完整邮箱、身份证或内部异常堆栈。
- 禁止写死默认租户、默认用户、测试密码、Nacos 地址、数据库连接和本机路径。
- 禁止 AI 触碰真实密钥/凭证、数据库密码或默认账号口令（疑似密钥只能告警，由项目负责人处理）；配置中心结构性调整（dataId 拆分/合并、import 顺序、`${}` 引用、Nacos 接入地址/namespace/group）允许 AI 自主完成，但必须保值不改值，不得擅自变更生产业务配置的实际取值。
- 禁止为了前端页面可用而绕过后端鉴权、授权、租户隔离、数据权限或乐观锁。
- 禁止在 `user` 仓库内复制其它同级项目源码；业务 RPC 契约缺失时回到真实 `../rpc-api` 实现，公共能力缺失时评估是否回到真实 `../utils` 实现。
