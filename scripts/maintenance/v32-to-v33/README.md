# PostgreSQL 17：Kodex v32 ↔ v33 成对原库迁移与未开写回退手册

本目录为 `#11078:8` 要求补齐的成对入口（[upgrade.sql](upgrade.sql)、[rollback.sql](rollback.sql)），通过 `\ir` 复用既有 [v32-to-v33.sql](../v32-to-v33.sql) 与 [v31-to-v32.sql](../v31-to-v32.sql)（仅 `v32` 只读校验分支），不复制 DDL、不改动任何已发布脚本。权威规则见外层仓库 `checklist/storage-evolution.md#存量数据迁移`。

状态声明：本组脚本仅完成本地编写，**尚未在任何 PostgreSQL 17 环境实测或验证，不可标为通过，不得作为现网执行依据**。**严禁用于已开写的生产 `v33` 数据库。**

## 根目录与依赖布局

必须在包含完整发行树的 `Kodex/` 目录下调用（不要单拷本目录或经 stdin/`psql -c` 传入），以保证以下相对 `\ir` 路径可解析：

- `scripts/maintenance/v32-to-v33/upgrade.sql` / `rollback.sql`
  - `\ir ../v31-to-v32.sql` → `scripts/maintenance/v31-to-v32.sql`
  - `\ir ../v32-to-v33.sql` → `scripts/maintenance/v32-to-v33.sql`
  - 再由上述两文件相对引用 `../../backend/persistence/src/main/resources/cloud-v29-isolation.sql`、`cloud-v29-verify.sql` 与 `cloud-v33.sql`。

## 变更对象、依赖与不可逆风险

- 升级新增：`cloud_providers.binding_generation TEXT NOT NULL DEFAULT pg_catalog.gen_random_uuid()::text`、约束 `chk_cloud_providers_binding_generation`、非 RLS 私表 `agent_compact_receipts`（主键 `(agent_id, command_id)`、外键级联至 `agents(agent_id)`、7 条 `CHECK`）、撤回 `PUBLIC`/`kodex_sql_ro`/自定义只读角色全部权限，并仅授非 owner `app_role` 对 `agent_compact_receipts` 的 `SELECT, INSERT, UPDATE, DELETE`。不修改历史 `agent_commits` JSON 正文。
- 逆向删除（仅限同会话未开写且另获授权）：按逆序以显式 `RESTRICT` 执行 `DROP TABLE agent_compact_receipts`、`DROP CONSTRAINT chk_cloud_providers_binding_generation`、`DROP COLUMN binding_generation`，并将 `schema_version` 受锁 CAS `33 → 32`。不使用 `CASCADE`，不触碰其他对象、权限或历史数据。
- 不可逆风险：一旦 `v33` 开写，新产生的 `agent_compact_receipts` 行及运行态已绑定/引用的 `binding_generation` 无法安全无损撤回；此时严禁降版回退、回拨 `schema_version` 或使用事务 `ROLLBACK`/全备代替反向 SQL，须在 `v33` 向前修复。

## 操作准入与禁用场景

允许前提（须全部满足）：

- 目标为 PostgreSQL 17，单事务原库执行，不默认全备、克隆、试还原或恢复库切换；不通过 `kubectl exec -i` WebSocket stdin 管道传大文件或备份。
- 同一可信表/schema 属主（owner）、同一条直连 `psql` 会话（不经过连接池）。
- `AUTOCOMMIT=on`、`ON_ERROR_STOP=on`、无活动外层事务（**禁止** `-1`/`--single-transaction` 和外层 `BEGIN`）、`READ COMMITTED`、读写会话、`standard_conforming_strings=on`、`row_security=on`，以及有限正 `lock_timeout` / `statement_timeout`。
- 升级前全部写入端、Worker、API、Admin、定时任务及业务连接已完整断开，且禁止重连、自动拉起或试写；停写隔离属于运维责任，不能靠空表或可填布尔量证明。
- 必须显式提供全部 `psql` 变量（脚本不提供脱离现场的默认确认值）：`target_schema`、`app_role`（纯 owner 部署显式传 `''`）、`read_only_role`（无自定义只读角色显式传 `''`）、`lock_timeout`、`statement_timeout`、`operation_id`、`isolation_receipt_ref`；`rollback.sql` 另须提供与 `isolation_receipt_ref` 不同的独立授权引用 `rollback_auth_ref`。以上引用禁止空值、空白或常见占位词。

禁用场景：

- 任何已开写过的 `v33` 数据库。
- 历史裸跑 `scripts/maintenance/v32-to-v33.sql` 升级得到的 `v33`（无会话封条，不可补签或重建凭证）。
- 断连重连、跨会话、连接池复用或已有无关事务介入后的 `v33`。
- `agent_compact_receipts` 非空、旧列或 `binding_generation` 摘要漂移、对象 OID 变化、出现未知触发器/规则/继承/启用态事件触发器或未决 prepared transactions。
- 禁止导出数据、放宽权限、`CASCADE`、手改版本号或跨进程搬行。

## 两段同会话调用方式（仅供获准后的隔离演练/受控窗口参考）

从 `Kodex/` 根目录以 `psql -X` 启动专用直连会话，不加 `-1`。两个入口各自管理一笔事务，并关闭 `ON_ERROR_ROLLBACK`，不与其他操作共用会话。所有尖括号占位符都必须替换；授权引用不是凭据本身，不要传入密钥。

```sql
\set ON_ERROR_STOP on
\set AUTOCOMMIT on
\set target_schema '<target-schema>'
\set app_role '<app-role-or-empty>'
\set read_only_role '<read-only-role-or-empty>'
\set lock_timeout '<finite-positive-lock-timeout>'
\set statement_timeout '<finite-positive-statement-timeout>'
\set operation_id '<stable-operation-id>'
\set isolation_receipt_ref '<external-isolation-receipt-ref>'
\i scripts/maintenance/v32-to-v33/upgrade.sql
```

说明：

- 若执行前为 `v32`：脚本在同一事务内先检查源状态与副作用，再以 `v31-to-v32.sql` 只读核验 `v32`、记录旧列 SHA-256 归一化摘要并取得 `upgrade_xid`，随后调用 `v32-to-v33.sql` 完成升级与契约核验，最后在 `pg_temp.kodex_v33_rollback_seal`（`ON COMMIT PRESERVE ROWS`）写入单条会话级封条（绑定操作、停写凭据、owner、session_user、库/schema/四表 OID、列号、约束 OID、角色 OID、`backend_pid`/`backend_start`、`upgrade_xid` 及仅含摘要的校验值，不存明文密钥或 `binding_generation` 原值）。
- 若执行前已为 `v33`：`upgrade.sql` 仅调用 `v32-to-v33.sql` 只读校验分支，**不创建封条、不授予回退资格**。
- 决定继续发版并放行流量前，**务必立即关闭该 `psql` 会话以销毁临时封条**。

仅在同一 `psql` 会话、`upgrade.sql` 提交后紧接的下一事务、持续停写隔离成立且另获独立逆向授权时，才可执行：

```sql
\set rollback_auth_ref '<separate-rollback-authorization-ref>'
\i scripts/maintenance/v32-to-v33/rollback.sql
```

`rollback.sql` 执行成功后会在同一提交事务内将封条标为已消费并 `DROP TABLE ... RESTRICT` 删除封条。若当前已为 `v32`，`rollback.sql` 会直接拒绝并提示只读对账路径，不做任何写入。

## 锁序、XID 保守防线与成本边界

- 固定锁序：`schema_version` → `cloud_providers` → `agents` →（仅 `v33`）`agent_compact_receipts`。
- `rollback.sql` 在新事务内先对四表取得 `SHARE ROW EXCLUSIVE`（避免在检查前用 `ACCESS EXCLUSIVE` 提前升级锁），确认无其他同库会话、无 `pg_prepared_xacts`、封条完整未消费且 `pg_current_xact_id_if_assigned() IS NULL`，再调用 `pg_current_xact_id()` 并要求 `rollback_xid::text::numeric = upgrade_xid::text::numeric + 1` 且 `pg_snapshot_xmin(pg_current_snapshot())::text::numeric >= rollback_xid::text::numeric`；通过后再升级至 `ACCESS EXCLUSIVE`（`agents` 维持 `SHARE ROW EXCLUSIVE`），变更前再次复核全部不变量。
- 保守副作用：全集群任意无关 XID 分配（包括同实例别库事务、子事务、autovacuum worker 等自动维护）都会破坏 `upgrade_xid + 1` 或 `pg_stat_activity` 检查并导致保守拒退；本防线**不能替代**运维侧全程停写与连续隔离责任。
- 成本（未实测）：`cloud_providers` 加带易变默认值的列会重写全表。原升级脚本与新入口各有前后摘要检查，升级至少包含四次摘要扫描，另计重写、唯一性校验及目录查询。回退另有删除列前后的摘要检查。还要计入 `agents` 计数、两侧历史脚本的契约复验、锁等待和 WAL。不会搬运 `agent_commits` 正文。不能拿原版升级的耗时作本脚本的停写承诺。
- 如果同实例有并行写入、后台维护等，无法提供本脚本要求的隔离窗口，须在停写前报告不具备回退条件，而不是到故障后才尝试。严禁通过关闭安全检查、伪造临时表、重置事务号或暂停无关业务来凑条件。

## 失答与断连对账

- 若断连、超时或提交结果不明：保持全部写入端停止，**严禁盲重跑 `upgrade.sql` 或 `rollback.sql`**。
- 先确认原会话、事务及未决提交已经结束，再由独立只读连接对账主库的 `schema_version`、对象和约束。**不要通过调用旧升级脚本来探测版本。** 它们是双分支入口，要求读写连接和受锁事务，在前一版本会写库。
  - 确认为 `32` 且无 `v33` 残留对象：对照 `v31-to-v32.sql` 的 v32 校验条件复核基线；确认旧版所需状态一致后，沿原发布授权恢复旧副本或立即交回恢复。
  - 确认为 `33`：对照 `v32-to-v33.sql` 的 v33 校验条件核对目标状态；原会话已断开、临时凭证已销毁，**不可再通过 `rollback.sql` 回退**。保持隔离，交发布负责人处理，不能拉起旧版。
  - 版本与对象不一致或复验失败：保持停写隔离并人工排查，不得强改版本号。

## 已知边界与缺口

- 数据库脚本无法独立证明外部停写、禁重连、禁自动拉起或 `isolation_receipt_ref` / `rollback_auth_ref` 的真实性，仅能拒绝缺失、空白和明显占位词；真实性与授权闭环仍由运维与发布负责人核验。
- 未验证 `psql` 在真实 PostgreSQL 17 上对本目录嵌套 `\if` / `\ir` / `\gset`、`DROP ... RESTRICT`、`pg_temp` 封条及 `v31-to-v32.sql` / `v32-to-v33.sql` 交互的实际行为。
- 本脚本只涵盖 `v32 ↔ v33` 停写未开写窗口，不替代常规灾备策略；也不为历史已上线 `v33` 或其他版本提供向下迁移。

## 将来获准后须完成的验收要求（当前均未执行）

1. 在获另行授权的隔离 PostgreSQL 17 实例上完成 `v32 → v33 → v32 → v33` 同会话完整往返，并核对 `cloud_providers` 旧列摘要、`binding_generation` 唯一非空、`agents` 行数、权限矩阵、`kodex_sql_ro` 拒访与 `pg_get_constraintdef` 规范化文本。
2. 黑盒覆盖拒退/拒跑分支：非空 `agent_compact_receipts`、旧列或 `binding_generation` 漂移、别库/同会话多余 XID 间隙、历史裸 `v33` 无封条、断连重连、封条已消费、`-1`/`BEGIN`/`AUTOCOMMIT=off` 嵌套调用、占位引用与相同授权引用、以及 `v33` 上重跑 `upgrade.sql` 不发封条。
3. 核验 `v32` / `v33` 失答后仅按已确认版本只读对账，不产生副作用写操作；记录真实规模耗时后再评估停写窗口。
