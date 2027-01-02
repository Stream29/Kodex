# 共享设置工作区离线手动映射与校验指南（保持 PG schema v32）

> **历史归档说明（TO42）**：原离线 Python 工具 `scripts/maintenance/migrate-shared-settings-workspaces.py` 已随 TO42 从当前工作树退役。本指南仅作历史记录留存；如需审计或复核历史映射步骤，请从退役前的原 Git 历史提交提取该脚本，不再从当前 HEAD 直接执行。

适用范围：将 `tenant_shared_settings`、`user_shared_settings` 中的旧目录字符串列表与 `defaultEnvironment` 离线手动映射为结构化 `AgentCwd(environmentId, path)` 与 `defaultWorkspace: SettingChoice<AgentCwd>`。

本流程保持 PostgreSQL `schema_version = 32`，不另占版本号，不改物理表 DDL、列名、索引、约束、RLS 或授权，也不修改历史导入脚本（`v21-to-v22.sql`、`v29-to-v30.sql`、已退役历史脚本 `v30-to-v31.py`、`v31-to-v32.sql`）。原工具 `migrate-shared-settings-workspaces.py`（已随 TO42 退役，查阅历史 Git 版本）采用 Python 3.9+ 标准库 + `psql`，无第三方依赖、不联网、不连 Redis。

> 本指南只定义流程与合成数据演练方法。真实数据清单导出、映射确认、隔离副本演练和生产停写切换均须另获授权；禁止把真实路径清单或映射文件提交入仓、写入看板卡或粘贴到日志。

## 前置契约与目标结构

- 配套目标版二进制须已完成 A1–A3 合流，且协同升号激活 `426` 版本门，禁止新旧写端混跑：
  - `SharedSettingsPatch.defaultEnvironment` 替换为 `defaultWorkspace: SettingChoice<AgentCwd>`。
  - 三份目录列表字段名不变，类型改为 `List<AgentCwd>`：`tenantContextDirs`、`rejectedTenantContextDirs`、`userCustomContextDirs`。
  - `preflightSharedSettings` 已按新契约严格解码并拒绝残留旧形状（仍沿用 `1 MiB` / `1,048,576` 字节 `BusinessJson` 预算）。
- 物理表与列维持 `v32` 原状（仅存 JSON 内容变化）：
  - `tenant_shared_settings`: `tenant_id`, `settings_json`, `context_dirs_json`, `revision`, `updated_at`
  - `user_shared_settings`: `user_id`, `settings_json`, `rejected_tenant_context_dirs_json`, `custom_context_dirs_json`, `revision`, `updated_at`
  - 上述两表及 `schema_version`、`tenants`、`users`、`cloud_environments` 均未启用 RLS；工具连接仍强制 `SET LOCAL row_security = on` 并校验 schema 受信（无 `PUBLIC` 或非受信 `CREATE` 权限）与目标表布局。

## 映射规则与拒收边界

工具严格遵守“不猜测、不清空、无双写、错即停”：

- 租户项与对应拒收复用同一映射：若旧字符串同时出现在 `tenant.context_dirs_json` 与本租户用户的 `rejected_tenant_context_dirs_json`，`export` 将该项列在只读 `inheritedTenantContextDirs` 中（无 `target` 字段）。用户若在 `orphanRejectedTenantContextDirs` 重复填写该路径，直接以 `tenant_rejection_conflict` 拒绝。
- 孤立（悬空）拒收保留：`rejected_tenant_context_dirs_json` 中已不在租户列表里的旧字符串列在 `orphanRejectedTenantContextDirs`，逐项手动映射并按原顺序保留，不得静默删除。若其目标 `environmentId` 指向本租户已吊销或已不存在的历史环境，须显式将 `allowDanglingEnvironment` 设为 `true`（禁止指向其他租户或个人私有环境）。
- 个人自定义目录可独立映射：`userCustomContextDirs` 逐项填写，允许与租户或拒收项指向同一 `AgentCwd`（个人补回已拒收目录的合法语义）。
- 碰撞阻断：同一列表内两个不同旧字符串映射到同一 `AgentCwd` 时拒绝（`mapping_collision`）；孤立拒收映射到另一个租户键产生的有效 `AgentCwd` 时拒绝（`orphan_rejection_collides_with_tenant`）。
- 归属边界：租户 `contextDirs` 和租户 `defaultWorkspace` 只能引用本租户未吊销的租户级环境（`owner_kind = 'tenant'`，`user_id IS NULL`）；个人 `userCustomContextDirs` 和个人 `defaultWorkspace` 只能引用本租户内未吊销且本人可见的租户级或本人私有环境。
- 默认环境确认：旧 `defaultEnvironment` 缺键则保持缺键（无关空行不改写、不递增 `revision`）；`default` 与 `unset` 直接转为 `defaultWorkspace` 同态；`set` 必须在 `defaultWorkspaceMapping.target` 显式确认 `{"environmentId", "path"}`（`~` 家目录或绝对路径二选一，绝不自动补 `~`）。若目标 `environmentId` 与旧值不同，须显式设 `allowEnvironmentChange: true`。
- 路径校验（原样保留，不规范化、不 `trim()`、不折叠空格或斜杠、不改盘符大小写）：拒绝空白、NUL、未配对代理项和裸相对路径（含 `repo`、`./repo`、`C:`、`C:repo`、`\repo`、`~user`、`~user/repo`、`\\`、`\\server`）。接受：
  - 显式家目录：`~`、`~/...`、`~\...`
  - POSIX 绝对路径：`/...`
  - Windows 盘根绝对路径：`[A-Za-z]:/...`、`[A-Za-z]:\...`
  - Windows UNC 根：`\\server\share...`
- 路径谓词对齐：`validate_workspace_path` 保持完整绝对路径谓词（拒绝 `\\` 与 `\\server`）；`SharedSettingsAlgebra.kt`（`requireSettingsDirectory`）中的 UNC 分支由同批 Kotlin 分片向本脚本对齐，不放宽 Python 校验。
- 严格 JSON 与预算：拒绝重复键、`NaN`/`Infinity`、未知键和旧新混合行（`defaultEnvironment` 与 `defaultWorkspace` 并存，或字符串与 `AgentCwd` 混排）。无关 `settings_json` 字段（含 `defaultRunner` / `sessionTitle` 的当前态与 legacy 态）语义保持不变；按 `BusinessJson.encode` 字节规则（含 `encodeDefaults = true`、`tier`/`thinkingLevel` 空值省略、`acp` `opts`→`overrides` 长度归一、`\f`→`\u000c` 6 字节转义、`expectedRevision = "0"`，因 `BusinessJson` 将 `Long` 编码为十进制字符串）核对两层均不超过 `1,048,576` 字节。
- 版号与环境漂移：`export` 记录 `sourceSnapshotSha256`、每行 `revision` 与 `sourceRowSha256` 及引用环境归属/吊销状态（展示名 `displayName` 仅作人工对照，改名不影响绑定键）。任一行增删改、版号漂移或被引用环境归属/吊销变化均阻断。

## 离线合成演练流程（零数据库）

先用完全虚构的合成快照验证映射流程。下列示例全部为合成占位值，不含真实路径或标识：

```json
{
  "format": "kodex-shared-settings-snapshot-v1",
  "schemaVersion": 32,
  "environments": [
    {
      "environmentId": "env-syn-tenant-a",
      "displayName": "syn-tenant-a",
      "ownerKind": "tenant",
      "tenantId": "tenant-syn-a",
      "userId": null,
      "revoked": false
    },
    {
      "environmentId": "env-syn-user-1",
      "displayName": "syn-user-1",
      "ownerKind": "user",
      "tenantId": "tenant-syn-a",
      "userId": "user-syn-1",
      "revoked": false
    }
  ],
  "tenants": [
    {
      "tenantId": "tenant-syn-a",
      "revision": 1,
      "updatedAt": "2026-12-28T00:00:00Z",
      "settingsJson": {
        "defaultEnvironment": {"type": "set", "value": "env-syn-tenant-a"}
      },
      "contextDirsJson": ["/syn/shared"]
    }
  ],
  "users": [
    {
      "userId": "user-syn-1",
      "tenantId": "tenant-syn-a",
      "revision": 2,
      "updatedAt": "2026-12-28T00:00:00Z",
      "settingsJson": {},
      "rejectedTenantContextDirsJson": ["/syn/shared", "/syn/orphan"],
      "customContextDirsJson": ["/syn/space "]
    }
  ]
}
```

依次执行（临时目录完成后立即删除）：

```sh
# 历史示例（须先从退役前 Git 提交提取 migrate-shared-settings-workspaces.py 到 $HISTORICAL_DIR）：
# 1. 导出可编辑映射模板（0600，默认拒绝覆盖）
python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" export \
  --input-snapshot "$TMP_DIR/synthetic-source.json" \
  --output "$TMP_DIR/mapping.json" \
  --report-json "$TMP_DIR/export-report.json"

# 2. 人工填写 mapping.json 中所有 target: null 后离线校验并输出合成目标快照
python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" check \
  --input-snapshot "$TMP_DIR/synthetic-source.json" \
  --mapping "$TMP_DIR/mapping.json" \
  --output-snapshot "$TMP_DIR/synthetic-target.json" \
  --report-json "$TMP_DIR/check-report.json"

# 3. 独立核验目标快照零旧键残余与 1 MiB 预算
python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" verify \
  --input-snapshot "$TMP_DIR/synthetic-target.json" \
  --report-json "$TMP_DIR/verify-report.json"
```

核对要点：租户项与对应继承拒收复用同一 `AgentCwd`；孤立拒收按原序保留；尾空格 `/syn/space ` 未被裁剪；无关 `settingsJson` 字段保持不变；仅发生实质变更的行递增 `revision`；`check-report.json` 与 `verify-report.json` 仅含坐标、计数、哈希、字节数与状态码，不含原始路径正文。

## 获授权后的停写、预检、切换与还原边界

下列步骤仅在另行获得生产/隔离库授权后执行；密码仅经 `.pgpass` 或 `PGPASSWORD` 注入，不写入命令行参数或日志：

### 1. 停写、全备与独立还原核验

1. 确认目标版二进制（已完成 A1–A3 与升号）和 `426` 版本门就绪；关闭新写入与自动拉起，排空在途任务后停止全部 API、Worker、Admin、定时任务和写入客户端，核对零残留写入连接。
2. 记录 `schema_version = 32`、各表行数与 `tenant_shared_settings` / `user_shared_settings` 初始 `revision`（不记录路径正文、配置值或凭据）。
3. 使用已获授权且具备 `BYPASSRLS` 或超级用户能力的备份角色执行一致性全备（例如 `pg_dump -Fc`，受控限权保存），并在独立空库完成还原与核验（例如 `pg_restore --exit-on-error --single-transaction`，确认属主、`FORCE RLS`、权限、行数和 `schema_version = 32`）。注意：`agents`、`agent_commits`、`schedules`、`acp_client_configs` 启用了 `FORCE ROW LEVEL SECURITY`，普通无 `BYPASSRLS` 属主无法直接 `pg_dump`；禁止放宽 RLS 或使用 `--enable-row-security`。

### 2. 在备份副本上导出、人工确认与演练

备份角色与迁移角色分离：导出/只读校验使用拥有完整读取权限的维护角色，`apply --apply` 必须使用 `tenant_shared_settings` 与 `user_shared_settings` 的表属主角色（保持 `row_security = on`）。

```sh
# 历史示例（须先从退役前 Git 提交提取脚本到 $HISTORICAL_DIR）：
# 导出映射清单（严格 0600 离线保管，不入仓）
python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" export \
  --target-database "$DB" --target-schema "$SCHEMA" \
  --pg-host "$PGHOST" --pg-port "$PGPORT" --pg-user "$OWNER_USER" \
  --output "$OFFLINE_DIR/mapping.json" \
  --report-json "$OFFLINE_DIR/export-report.json"

# 人工逐项确认并填写 mapping.json 后，在隔离副本执行 dry-run（默认始终 ROLLBACK）
python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" apply \
  --target-database "$DRILL_DB" --target-schema "$SCHEMA" \
  --pg-host "$DRILL_HOST" --pg-port "$DRILL_PORT" --pg-user "$OWNER_USER" \
  --mapping "$OFFLINE_DIR/mapping.json" \
  --report-json "$OFFLINE_DIR/drill-dry-run.json"

# 在隔离副本单事务提交并复验
python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" apply \
  --target-database "$DRILL_DB" --target-schema "$SCHEMA" \
  --pg-host "$DRILL_HOST" --pg-port "$DRILL_PORT" --pg-user "$OWNER_USER" \
  --mapping "$OFFLINE_DIR/mapping.json" \
  --apply \
  --report-json "$OFFLINE_DIR/drill-apply.json"

python3 "$HISTORICAL_DIR/migrate-shared-settings-workspaces.py" verify \
  --target-database "$DRILL_DB" --target-schema "$SCHEMA" \
  --pg-host "$DRILL_HOST" --pg-port "$DRILL_PORT" --pg-user "$OWNER_USER" \
  --report-json "$OFFLINE_DIR/drill-verify.json"
```

在隔离副本上核对：顺序、拒收（含孤立/悬空项）、有效值摘要、无关 patch 保留、仅变更行 `revision + 1`、`schema_version` 仍为 `32` 且引用表摘要未变。随后运行目标发行版 `preflight-shared-settings`（见 [preflight-shared-settings.md](preflight-shared-settings.md)），确认新 Kotlin 解码器与预算检查同样以退出码 `0` 通过。

### 3. 正式停写执行与切流门禁

1. 再次确认停写与备份有效，先执行不带 `--apply` 的 dry-run（核对无 `snapshot_drift` / `revision_drift` / `environment_drift`），再追加 `--apply` 单事务执行。
2. 事务按固定锁序（`schema_version` → `tenants` → `users` → `cloud_environments` → `tenant_shared_settings` → `user_shared_settings`）加锁，全部写入使用 UTF-8 hex 传输和原值 + `revision` 条件更新，提交前在同事务内复读全部两表核验零旧键残余、预算、引用表不变、未变更行 `updated_at` 不变以及目标摘要完全一致；若任一步失败则整体回滚。
3. 提交后执行 `verify` 与目标发行版 `preflight-shared-settings`；确认通过并验证 `426` 版本门隔离旧客户端后，再统一切换全部配套目标版服务并恢复写入。

### 4. 退出码、失败处置与还原边界

- 退出码 `0`：当前命令完成（注意未带 `--apply` 的 `apply` 始终回滚，不写入数据库）。
- 退出码 `1`（环境/语法/IO/权限/SQL 错误）或 `2`（映射缺失、冲突、碰撞、路径/归属非法、版号/摘要漂移、混排、超预算、已迁移）：若事务已开启，提交前已回滚；数据库保持原状，排查原因后可重新预检。
- 退出码 `3`（`status = "outcome_unknown"`）：`COMMIT` 期间或之后断连/异常。保持全部写端停止，禁止盲目重跑；先确认原 PG 会话与事务已结束，再新开连接执行 `verify` 并对照 `revision` 与摘要确认是否已提交。
- 开写前如需回退（包括已提交但尚未放流写入）：保持全部进程停机，由获授权且能完整保留属主、`FORCE RLS` 与权限的角色恢复停写点经独立校验的 `v32` 全备，并切回配套旧版二进制后再放行。不得只改回旧二进制而保留已转换数据。
- 开写后如需回退：禁止用旧备份覆盖新写入，也禁止手工改写 `schema_version`；须在当前 `v32` 与目标版契约上向前修复。

## 未验项

- 本次修正（`current_user::regrole`、`capture_pg_reference_digests` 四条查询补 `;`、`expectedRevision` 按字符串 `"0"` 编码）仅完成离线静态核对与纯合成参数检查，未连接任何 PostgreSQL 实例。
- 待原验证席在隔离 PostgreSQL 17 副本上复测修正后的全部子命令与目标版 `preflight-shared-settings`（尤其 1,048,576 / 1,048,577 字节边界及 `\\`、`\\server` 对齐后行为）。
- 既有未覆盖项仍包括：`apply --apply` 提交断连触发 `outcome_unknown`（退出码 `3`）、协同升号与 `426` 版本门实际拒接、在线 HTTP/CLI/Web/TUI 读写、TLS `verify-full` 及生产规模停写排空与回退演练。
