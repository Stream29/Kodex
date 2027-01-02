# Kodex 极轻端到端冒烟底座（`scripts/smoke/` · E2E40 R2a）

一条入口，三类黑盒证据，一次受控滚动；纯 Python 3.11+ 标准库核心，三项离线锁版依赖（`aiohttp`、`redis`、`PyYAML` 及传递依赖清单）按需懒加载。不建 Gradle 模块、不建 DSL、不导入业务类、不复制部署编排。

## 入口与模式

```bash
# 纯不变量单测（零外部依赖，随时可离线本地跑）
python3 -I -B -m unittest discover -s scripts/smoke/tests -v

# Layer 1 共享单轮（1A -> 1B -> 1C 共用同一目标进程与 U2 共享句柄；需离线 Linux amd64 专槽）
python3 -I -B scripts/smoke/run.py local --config /etc/kodex-smoke/slot.json --wrap-systemd

# 独立分项：1A（迁库）/ 1B（生命周期与 SSE）/ 1C（Daemon、双租户 SQL 与 ACP）
python3 -I -B scripts/smoke/run.py 1a --config /etc/kodex-smoke/slot.json --wrap-systemd
python3 -I -B scripts/smoke/run.py 1b --config /etc/kodex-smoke/slot.json --wrap-systemd
python3 -I -B scripts/smoke/run.py 1c --config /etc/kodex-smoke/slot.json --wrap-systemd

# Layer 2A 默认离线静态硬门（Helm lint/template + 离线 kubeconform + Caddy 2.11.7 全 4 态验证）
python3 -I -B scripts/smoke/run.py 2a --config /etc/kodex-smoke/static-2a.json

# Layer 2B 独立批准集群滚动（默认永不自动触发，需显式不可重用审批元数据与独立静态 kubeconfig）
python3 -I -B scripts/smoke/run.py 2b --config /etc/kodex-smoke/cluster-2b.json --wrap-systemd

# 只读预检（与 --wrap-systemd / --reclaim-active-ledger 严格互斥；检查宿主机、摘要与未结单，不启动服务）
python3 -I -B scripts/smoke/run.py local --config /etc/kodex-smoke/slot.json --dry-run-validate

# ExecStopPost 固定唯一槽账本回收（不接受任意账本路径，显式传原模式）
python3 -I -B scripts/smoke/run.py --reclaim-active-ledger --reclaim-mode local --config /etc/kodex-smoke/slot.json
```

## 完整文件清单（18 件非缓存文件）

| 序号 | 文件 | 职责（对应 E2E40 R2a） |
| --- | --- | --- |
| 1 | `scripts/smoke/__init__.py` | 规范 ID、摘要与合法/systemd 托管模式常量 |
| 2 | `scripts/smoke/run.py` | 唯一 CLI 入口、`--wrap-systemd`、`--dry-run-validate` 与固定槽账本 `--reclaim-active-ledger` |
| 3 | `scripts/smoke/config.py` | U0 受信根（`/etc/kodex-smoke`）不可变配置校验、全工具/JAR/Native/四件 Sample-A 不可写 SQL 单次 `O_NOFOLLOW` 读入内存摘要/网络隔离证明前置 SHA-256 核验、直系同级布局 `compute_run_layout`、按角色环境白名单、PEP 427 wheel 文件名及离线依赖锁核对 |
| 4 | `scripts/smoke/ledger.py` | U0 `r`、`umask 077`、排他目录创建与 `dev:ino` 回收校验、全量写入原子 `fsync` 账本、真实 cgroup + `systemctl show` 精确 `RuntimeMaxUSec` 与完整 9 项 `ExecStopPost` 参数列表校验、全量短/长子进程统一持久化 PGID 注册（持久化失败即停业务留未知态、`Popen`/注册/`fsync` 后重算严格剩余等待时间）、恢复缺写者身份拒删、外资源先删/临时与 TLS 目录后删的单一绝对清理截止、SIGTERM/SIGKILL/reap 严格共用原 `hard_cap` 零续时（耗尽时仅发必要信号并做非阻塞 `poll`，未证实退净即保留监督记录、非零退出并留单拒删）、同启动周期内同次运行正常收尾与 `ExecStopPost` 共享宿主 `boot_id` 绑定单调截止及 UTC 回拨异常检测防重开预算、纯固定枚举零任意后缀错误元数据脱敏 |
| 5 | `scripts/smoke/stub_server.py` | U1/U4 懒加载 `aiohttp` 严格队列回环 API-Key HTTP/SSE 桩（入站即记到达序号、非空字符串标记强校验、确定性流栅栏超时 fail-closed、两次 EOF 截断、停机线程存活复核） |
| 6 | `scripts/smoke/local_stack.py` | U1/U2/1C PG17 统一 OID 字符串/空 `public`/FORCE RLS 预检与单事务锁内递归 TOAST-aware `pg_depend` 闭包、B 未交付期间无条件关闭 `pg_aux_schema` 自动删除（不凭配置布尔值放行、`r8_view` 绝不回退维护者属主）、Redis 三方实例锁与严格不膨胀剩余预算的 socket 超时（剩余低于最小可执行下限或 `settimeout()` 失败即 fail-closed 拒删）及每次 `UNLINK` 前复查绝对截止、`psql -f -` stdin 无明文 SQL 进 argv、真实 `EnvironmentInventory` `unixCommand` 与结构化双凭据 `auth.yml`、两轮脚本实收强制核对原登记 `environmentId`、严格 `outcome=failed` + 每轮 stderr 哨兵 ACP 失败核验 |
| 7 | `scripts/smoke/migration_smoke.py` | U3-A 通过已验内存 SQL 字节经 `psql -f -` stdin 执行、区分存储 `environment_id` 与公开 `display_name`、四表无歧义 JSON 数组行级 SHA-256 摘要（含 `agent_commits.id`/`source_event_id`、`cloud_providers.binding_generation`/模型覆盖/能力配置/库内哈希凭据与 `cloud_environments.revoked_at`）、逆向开门强制核实探测表存在且恰含唯一种子行；U3-B 在 `run.py` 入口首次资源申请前零副作用阻断门（缺前置或未联调 `0.24.0` 制品绝不建目录/PG/Redis/桩，绝不代跑 A） |
| 8 | `scripts/smoke/lifecycle_smoke.py` | U4 1B 严格类型 `ParsedAgentStatus`/显式空闲集、两槽跨绑定本地 Handoff、`evaluate_auto_compact_comparison` 核实生效窗口与两轮成功、两次 SSE 截断独立字符串标记绑定与非取消失败 |
| 9 | `scripts/smoke/static_gate.py` | U5 2A 单槽独占锁、`dev:ino` 归属清理、完整载荷（禁 32 KiB 截断）、强制 PyYAML 同份解析对象逐项校验 `metadata.namespace`（覆盖流式 YAML）、`(chart, isolated, stage)` 联合矩阵、完整多地址 `trusted_proxies static` 与单行/多行块式 `@* { remote_ip ... }` 完整可信源集核验（未支持语法 fail-closed）、按 snippet 作用域校验 `(api)`/`(bridge)` 精确无头服务 FQDN 与端口及 `(edge_api)->import api` / `(edge_bridge)->import bridge` 对应绑定与边导入端口（未知/重复/越界绑定 fail-closed）、以及 `__[A-Z0-9_]+__` 模板占位符检出 |
| 10 | `scripts/smoke/rolling_cluster.py` | U6 2B 完整执行材料审批绑定、损坏/残缺 nonce 记录 fail-closed 拒用、服务端真实 `SelfSubjectReview` 身份分离与域外 `SelfSubjectRulesReview` 纯校验器、单调无容差 Step-10 冻结防漂移、逐 `round_id` 独立完整矩阵（禁跨轮补证）/完整轮次频率/UTC-单调钟一致性/请求绑定 WS 上下游槽位证据纯判定器、UID 前置删除构造；**在 HU39 真实基线引导、Step-10 提交前冻结交接与域最小权限实证契约交付前，2B 在消费 nonce 与创建 namespace 前确定性零副作用 `blocked`** |
| 11 | `scripts/smoke/samples/rmf38_private_table/seed_prior_snapshot.sql` | 对齐真实 PG33 DDL（`users`/`cloud_providers`/`cloud_environments`/`agents`/`agent_commits`）的双租户前代合成快照（`environment_id` 与公开 `display_name` 分离） |
| 12 | `scripts/smoke/samples/rmf38_private_table/expand.sql` | RMF38 §3 实例化同号可逆私表 `expand.sql`（禁 `-1`、会话锁、`schema_version` AX、精确形态校验） |
| 13 | `scripts/smoke/samples/rmf38_private_table/rollback-expand.sql` | RMF38 §3 实例化 `rollback-expand.sql`（锁内强核私表存在、`CURRENT_USER` 属主与列形复核、零额外写且唯一种子行 `id=1` 必存在、`NOWAIT AX`、`DROP RESTRICT`、删后复核） |
| 14 | `scripts/smoke/samples/rmf38_private_table/contract.sql` | RMF38 §3 实例化 `contract.sql`（锁内强核私表存在、`CURRENT_USER` 属主、OID、列形、单行、零外部依赖、`NOWAIT AX`、`DROP RESTRICT`、删后复核） |
| 15 | `scripts/smoke/requirements-lock.txt` | 直接与传递离线依赖版本锁及基于 PEP 427 wheel 分段解析、带批准清单一致性校验的 `/etc/kodex-smoke/requirements-hashed.lock` 生成与 `--require-hashes` 安装说明 |
| 16 | `scripts/smoke/README.md` | 本文档 |
| 17 | `scripts/smoke/tests/__init__.py` | 单测包标记 |
| 18 | `scripts/smoke/tests/test_smoke_invariants.py` | 零外部依赖纯不变量与离线链路单测（复用生产共享纯函数 + 真实公开载荷 + 单一变量反例，跨 Linux `1777 /tmp` 与 macOS 可运行） |

## 诚实界限（已闭合纯不变量 vs 刻意前置阻断 vs 未实跑）

- **当前仅通过离线纯不变量单测验证（`py_compile` 与 `unittest`，无真实外部环境执行）**：
  - `U0–U6` 的共享纯校验、固定枚举零任意后缀错误元数据、锁与账本原子写、全量进程持久化注册与 `Popen`/注册后重算剩余预算、SIGTERM/SIGKILL/reap 严格共用原 `hard_cap` 零续时（截止耗尽时仅非阻塞 `poll` 并在未证退净时保留监督记录与未结单）、同启动周期同次运行正常收尾与 `ExecStopPost` 共享宿主 `boot_id` 单调截止与 UTC 回拨异常检测、Redis 严格不膨胀下限与 `settimeout()` 失败拒删及每次 `UNLINK` 前复核截止、目录/PG/Redis/K8s 归属门、1A 公开显示名与四表完整字段（含 `agent_commits.id`/`source_event_id`、`cloud_providers.binding_generation` 与 `cloud_environments.revoked_at`）行级摘要及探测表唯一种子行门、1B 标记注册到 SSE 判定全链路、1C 双租户独立环境构造与脚本 `environmentId`/严格 ACP 失败校验、2A 结构化 YAML 命名空间与完整多地址可信代理/单行与块式 `remote_ip` 源集/按 snippet 作用域校验 `(api)`/`(bridge)` 上游 FQDN+端口与 `(edge_api)->api`、`(edge_bridge)->bridge` 对应绑定/`__VAR__` 占位符核验、2B 审批绑定/fail-closed nonce 存储/`SelfSubjectReview` 身份分离/域外 `SelfSubjectRulesReview`/无容差 Step-10 冻结校验/逐轮完整矩阵与请求绑定 WS 槽位纯判定器、以及 PEP 427 wheel 解析。
- **当前明确未交付并刻意在任何破坏性操作前阻断的部分**：
  - **U3-B（跨版本 B 迁库与附属模式自动回收）**：须待 `0.24.0` 制品与 R2b 整包协同落位；当前 `mode=b` 在入口首次资源申请前零副作用 `blocked`，且回收器无条件拒绝任何 `pg_aux_schema` 自动删除（不以配置布尔值替代原单授权）。
  - **Layer 2B（受控集群 13 步滚动实跑）**：默认永不自动触发；由于 HU39 同执行器的隔离基线引导协议、Step-10 提交前冻结交接协议及集群域最小权限实证边界尚未在本仓交付接入，当前 2B 在消费一次性 nonce 与创建任何 namespace 之前确定性返回零副作用 `blocked`（不产生空 namespace、不消费审批 nonce）。待上述真实契约落地并接入后方可解除前置阻断；2B 演练亦不替代生产纳管、备入口、签验、容量、恢复或 H6 证据。
- **当前尚未在真实环境实跑（保持未证状态）**：
  - 尚未在离线 Linux amd64 专用槽对真实 PG17（含 `pg_depend` 递归闭包与四件 RMF38 SQL）、Redis、Java 25 JAR、Native CLI 与 systemd 瞬态 service 实跑 Layer 1（`local`/`1a`/`1b`/`1c`）；
  - 尚未对真实 `helm`/`kubeconform`/`caddy 2.11.7` 二进制实跑离线 2A；
  - 尚未在真实离线测试集群实跑 2B。
