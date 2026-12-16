# DeepSeek Gate B：合成入口与受限的官方请求

在 Kodex 工作树进入 `scripts/gateb`。#12 用户已答复「两阶段合计不超 30 元」。Gate A 按峰时预留 ¥0.30，Gate B 最多 ¥29.70，包含所有未知结果的预留。仅 #3355 在本轮授权内执行；以下默认走离线入口：

```sh
uv run --offline --no-project --no-python-downloads python -I -B offline.py
```

`offline.py` 用本地 Git 对象 `ef51d4149` 中的 `SharedKodexCliInstructionsImpl.kt` 和 `AgentContextPrefixRenderer.kt` 重建 NoQuestion 样本。空设置指令、无文档和技能的首个根会话中，CLI、NoQuestion 运行时、持久指令按顺序用两个 LF 连接，末尾无换行。UTF-8 SHA-256 必须是 `0d2ff621186ef3d2793af51568c1ff03e6ca100da8f9ab5853fccb64d5d85bbf`。源码缺失或变更时先复核，不自动刷新白名单。

其余检查均用内存中的合成 HTTP、管道帧和模拟上游：两条路由、错票与多余票据、关闭状态、上下文、工具名单、目录、SSE、用例顺序和额度。未启动服务、调用产品、读取凭据、建立 SSH 或发送真实请求。这里不执行 Kotlin 序列化、SQL、文件账本或真实管道；工具说明和参数仅检验字段结构，不比对完整 schema。

## 本机隔离产品入口

Mac 需要非 root 用户、`sandbox-exec`、Python 3.10+、支持 LZ4 的 PG17、Redis、JDK 和同一份集成版源码已生成的 Cloud Backend classpath 与 Native `kodex` core（非下载器）。classpath 各项用绝对路径，以 `:` 分隔。下列命令使用路径占位。

```sh
uv run --offline --no-project --no-python-downloads python -I -B gateb.py \
  --cli /absolute/path/kodex.kexe --java /absolute/path/jdk/bin/java \
  --classpath '/absolute/path/backend.jar' --pg-bin /absolute/path/postgresql@17/bin \
  --redis /absolute/path/redis-server --stage all --synthetic
```

`--synthetic` 不建 SSH 通道、不碰付费账本。`catalog` 查目录；`search` 用四个不同输出核对两条路由和禁用；`session` 从首个 Flash 文本会话继续运行 `synthetic.py`，`all` 合并三者。子进程只允许访问本机临时端口。`completed` 记录消费端已确认项，`loopback_requests` 只表示本机收到请求，`simulated_reserve_fen` 不计费。

1. 新根会话使用固定的标题 JSON 和 `read_media` 调用，读取本次工作目录生成的 1×1 PNG。检查标题写入、第二次请求同一 call ID 的调用与结果、图片 URL 和 `original`。
2. 保留临时 PG 和 Redis 重启后端，再用 `agent config set` 切 Flash → Pro → Flash。等配置生效后用 `agent submit` 检查实际模型、图片与工具配对，历史中只允许一次 `tool_read_media`。
3. `agent compact` 后等摘要落库。合成长文本使摘要有实际缩短空间，再返回 A4 的 400、摘要和缩短后的重投。普通 400 必须停止，不能走摘要。合成 usage 只供解析，不证明官方计费、模型行为或真实窗口上限。
4. 用 `agent config set` 将同一会话切到本机 ACP 合成对端，写入长正文，再切到禁用摘要的 12,000 token CodexApi。目标首包须带宿主回读指引，不得携带长正文。再切回禁用摘要的 DeepSeek，重启后发送唯一标记，首发返回 A4，重投必须包含一次新标记。
5. 两次目标回读均由本机合成对端以临时实例的 `agent sql --stdin` 执行实际指引中的查询，再按 `(commit_index, ordinal)` 读取原 `read_media` 的图片及 `detail`。恢复后再重启并继续，检查新标记各一次、旧正文和工具不重新装入，原工具记录一份、接手和续跑答复各一份。这证明只读入口和目标请求可用，不是外部模型自主调用工具的证据。
6. 在同一合成会话继续切回 CodexApi，检查目标首包带有 DeepSeek 的续跑答复且未装回旧长文。再由本机 ACP 生成新长文并直接切到 DeepSeek，核对普通全量回放携带前序答复和 ACP 长文。两个方向都核对新输入一次、无跨协议游标、答复各落库一次，原工具仍只有一条。

### 同一会话的 ChatGPT OAuth ↔ DeepSeek 首包

将示例末尾换为 `--stage session --synthetic --oauth-switch`。classpath 需包含同版 `:app-cloud-backend:compileTestKotlin` 生成的 test/main classes 及运行依赖。只有该模式用 `GateBOAuthBackend` 启动临时服务；生产 `user init`、Native CLI、Provider 仓储和模型 HTTP 客户端沿用正常入口。设备码由 `FixtureLogin` 合成，目录、账户用量、个人资料、Responses 全部访问本机回环。此模式拒绝正式账本和中继参数。

同一根 Agent 先在 OAuth 生成含模拟密文的历史，切入 Flash，再切回 OAuth。每次提交前等待配置生效，按目标地址、认证头、模型和消息顺序检查三个实际 POST。两次切换均检查旧可见历史和新输入各一次、无跨协议游标或私有推理，再核对终态、重启后的答复和三条推理记录。该模式只验证合成身份的本地 HTTP SSE 接手，不代表真实账号授权、外部模型或 WS 行为。

### 已有跨协议复现入口

复用已有 Kotlin 入口，不对 OAuth、CodexApi 或 ACP 发真实请求。按需只选下列场景；`--synthetic` 的通过不代替它们：

- `agent-state/core/.../DeepSeekResponsesProjectionTest.kt:30,47,80,104,130`：明文/伪密文、消息图和工具图、旧轮配对、重启、普通超窗。`openai/client/.../DeepSeekResponsesTest.kt:76,169` 对照实际线缆、A4 与普通 400。
- `agent-state/core/.../SwitchLlmTest.kt:53,95,140,391,505`：剪辑、可用摘要与回读、Steer 后首次明确超窗、离线 ACP 源、结算与漂移。第 140 行的长旧输入与新增输入可用于重现首发恢复。`app/cloud-backend/.../SwitchLlmEndToEndTest.kt:694,939` 已有队列 Patch/Target 和 ACP 互切入口。
- 全流程使用临时本机 ACP 与 CodexApi，并非真实 agy、code4ai 或 OAuth 账户。`--synthetic` 不验证这些外部服务及真实计费。

## 本轮官方验收：完整产品请求

在隔离产品命令中用 `--approved-gate-b --product --confirm-peak-rates --remaining-fen "$REMAINING_FEN"` 替换 `--synthetic`，单独选 `--stage search` 或 `--stage session`。参数不授予新的付费权限，已完成的样本不重发。首次确认官方余额、既有账本和[模型价](https://api-docs.deepseek.com/zh-cn/quick_start/pricing)、[Codex Alpha Search 计费](https://api-docs.deepseek.com/zh-cn/guides/search/)。客户端与后端复用集成版，Mac 隔离服务只访问回环；受控中继使用 `kodex terminal spawn --env thinkpad-ubuntu --no-tty`，ThinkPad 子进程只向官方端点发送请求，使用本机既有配置。中继核对产品票据和头部，保留原始请求体，响应完整检查后交给实例。只允许模型调用一次本轮合成 PNG 的 `read_media`，其余工具不执行。不能证明直连、真实 Key 入库或流式延迟。

`search` 保留完整 `id` 和命令，核对四例 CLI 输出与禁用路由。`session` 从空会话进入媒体旅程，跳过已完成计费的单轮 Flash。`--resume-at pro|flash|manual|automatic|retry` 用合成响应重建指定步骤以前的历史；只在核账后选择下一项，不能据此宣称从原实例恢复。`fixture_steps`、`source=fixture` 及重启时的缓存目录刷新不计作官方调用。增长长文与 A4 错误由本地注入，自动摘要和重投分别核实。`requests` 记录调用，`completed` 为产品侧确认，HTTP 200 不能代替落库证明。

`--stage session --text-evidence --synthetic` 使用独立纯文本样本。标题用同一 JDK 的 `jshell` 调用后端 `sanitizeGeneratedSessionTitle`，分开检查运行状态、规范化标题、最终消息、摘要内容及只读 SQL 顺序。此入口禁止所有工具调用。正式模式只转发新问答、标题、手动摘要及恢复后的答复；目录、长文、A4 拒绝和自动摘要均为本地夹具。加 `--resume-at manual` 时改用独立虚构书单，标题和问答在本地生成；`--resume-at retry` 还会在本地生成手动摘要。此前付费结果和 504 未结算预留均不得重发或重置。

同一账本中模型每次先同步写入 `hold:余额`，按 1,048,576 输入和 393,216 输出、峰时全未命中预留 Flash 525 分、Pro 2006 分。仅在完整终态核对 usage 后写 `settle:余额`，按每百万 token Flash ¥2/8，Pro ¥9/27 逐请求向上取整至分；搜索每例预留 2 分，官方成功价 ¥0.005。未结算预留不退，停止后先核账；无余额重置入口。`reserved_fen` 总额是已结算上界与未释放预留之和，单行是调用前上界，不能将两者相加。

## 固定样本（不带 `--product`，本轮未使用）

仅在获得明确授权并核实费率后，将上述命令的 `--synthetic` 替换成 `--approved-gate-b --remaining-fen "$REMAINING_FEN" --confirm-peak-rates`。`REMAINING_FEN` 是已扣除其他已用或在途费用的整数分，不超过实际授权余额且最多 2970。参数是操作者对授权和计价的确认，不自行授权。旧临时目录若有 `.remaining-fen`，须先对账并取更低余额，绝不同时启动旧入口。

Mac 必须已有指向 `thinkpad-ubuntu` 的可信非交互 SSH 连接和已登记的主机密钥。远端要求 Linux、主机短名 `thinkpad-ubuntu`、非 root 和 Python 3.10+。Mac 脚本自己创建私有管道，以 `ssh -T` 把 `thinkpad.py` 送入远端 Python 内存，不安装文件、不开远端监听端口。不要传 Key、重定向 env 文件、开启 shell 跟踪或手工执行中继。ThinkPad 仅在本机按登录用户目录只读 `~/ACodeSpace/deepseek.env`，要求非符号链接、本人所有，单个 `DEEPSEEK_API_KEY=…`，允许 `export` 和成对引号，不做 shell 展开。路径、字段或主机名不符时停止。真实 Key 只由 ThinkPad 发往固定的 `https://api.deepseek.com`，不跟随重定向、不走环境代理、不重试。

Mac 新建临时 Home、合成目录、回环 PG17、Redis、后端、Native CLI 登录及前台 daemon，子进程沙箱限制出站端口。Mac 本地 HTTP 入口接收两个 Provider 各自的随机票据，每次运行重新生成。每次转发仅传固定用例名及对应票据，ThinkPad 按次序和限额分别检查。Mac 拒绝其他历史、非文本输入、非白名单指令、托管工具和意外搜索参数。五个外部上下文来源均关闭，自定义来源、MCP 和 hooks 必须为空。内置 NoQuestion 指令按源码 SHA-256 校验，合成环境只允许指定目录、已知 shell、UTC 日期和空名首个会话。模型请求在 ThinkPad 重建为单条固定提问，不发本地环境、指令或工具定义；搜索使用新的合成 ID。响应在 Mac 完整校验后才交给产品，不执行工具。会话 ID、指令或序列化结构漂移须先核对产品源码，不能直接放宽白名单。

仅 `search` 和 `all` 签发独立搜索票据。目录核对两个模型的精确 ID、名称、上下文、最大输出、支持档位 `low/high/max` 和默认 `high`。会话要求两条用户输入（合成环境、固定问题）和指定指令。工具按该提交的 `CloudRemoteToolAdapters.createRemoteToolSet` 和空 `additionalToolSpecs` 核对 `spawn_terminal`、`read_media`、`apply_patch`。静态 `visibleToolSpecs()` 另列 `update_plan`、`await_event`，本验收不证明这两项已接入云端。

仅接受完整 `response.completed.output`，允许前置推理，最终只允许一条 assistant 消息和一个内容恰为 `GATEB_OK` 的 `output_text`。校验响应 ID、用量合计、已出现的输出槽和文本片段，拒绝终态后额外数据。按 Gate A 单行 JSON 帧设计，不覆盖省略终态输出、跨行 SSE 或流式重排恢复。

`--confirm-peak-rates` 表示已核实目录免费、Flash 输入不超过 ¥4/百万 token、输出不超过 ¥20/百万 token、单查询 `/alpha/search` 不超过 ¥0.02 且无额外收费。脚本不获取价格。Flash 按 1048576 输入和 1024 输出预扣，搜索按次预扣。费率或目录变化时停用。

| `--stage` | 观察范围 | 最多上游请求 | 最多预扣 |
|---|---|---:|---:|
| `catalog` | 添加、脱敏列表、自动及显式刷新、两个远端模型 | 2 | ¥0 |
| `session` | 目录 + Flash low 一次，SSE 终态、usage、CLI 绑定与临时 PG 最终答案 | 3 | ¥4.22 |
| `search` | 目录 + 空会话；合用和仅搜索各两次，交叉覆盖全局/Agent、`-q`/JSON、high、请求头与输出；关闭后两入口均须报告未配置且无中继连接 | 6 | ¥0.08 |
| `all` | 在同一隔离实例上合并上述子集 | 7 | ¥4.30 |

工作树共用 `~/.kodex-deepseek-gateb-2020.fen`，独占锁下追加余额；每次计费调用前先写入并同步，断连不退。跨主机与外部费用仍须集中核账。保留 stdout 单行 JSON：`stage` 为停止位置，`completed` 为消费端已核实项，`requests` 含路由、预留、`outcome_unknown` 或 `reply_received`、可见 usage；`ceiling_fen` 为估算上界。结果未知先对账，不重发。正常退出、失败和 SIGTERM/SIGINT 均清理本次临时实例和管道；强杀或断电后先核对残留及账本。

本轮 Mac → ThinkPad SSH 不可用，正式收据来自上面的完整产品入口。固定样本 `all` 只覆盖表中子集。
