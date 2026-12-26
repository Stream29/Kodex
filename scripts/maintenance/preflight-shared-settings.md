# 共享设置切换前预检（PG v22）

先在隔离副本演练。切换前停净所有写者，禁止自动重启，确认在途事务结束并备份。v21 导入或恢复备份后也须重检。勿先开放扫描。

用目标发行版的 Cloud Fat JAR，明确核对主机、端口、库、schema 和身份。通过 `KODEX_PG_PASSWORD` 提供密码。使用已有权完整读取 `schema_version`、`user_shared_settings` 和 `tenant_shared_settings` 的维护身份，不给 `kodex_sql_ro` 扩权。

```sh
java -jar "$CLOUD_JAR" preflight-shared-settings \
  --pg-host "$HOST" --pg-port "$PORT" --pg-database "$DB" --pg-schema "$SCHEMA" \
  --pg-user "$MAINTAINER" --pg-ssl-mode verify-full --pg-ssl-root-cert "$CA"
```

命令不启动服务、不迁移。它在同一只读事务中核对库、schema 和版本，按主键分批检查两表。目标版中各层用规范目录及完整拒收，按 `expectedRevision=0` 的 CAS 请求编码，UTF-8 不得超过 `1 MiB`（`1,048,576` 字节，旧版 `v0.20.3` 为 `16 MiB`）；写请求 HTTP 原始正文仍保留 `16 MiB` 限额并按真实版本独立限长。异常行仅报作用域、键、版本及可得字节数。只以正常退出码 0 判定全量容量检查通过；失败或中断均不得切换。

容量检查不验证路径意图。另由获授权者在同一停写窗口按原始三列逐主体比对新旧规范键、拒收（含隐藏项）、生效顺序及扫描目标。尾部连续空白和 `/` 全部裁去，可能上移到父目录甚至根；显式 `C:/` 与 `C:` 不再等价，旧拒收可能失效。不得猜补盘根。差异由租户 Owner 和受影响的个人分别确认；未确认、无法核全或数据变化时不放行。不得记录路径正文或跨用户披露。

只为已获准维修的层开放受控旧版入口。原权限主体用 `settings get --scope user` 或 `--scope tenant` 取版，按同一主体、层和版本核对持久原值，保留隐藏拒收；用 `settings set` 整层替换。版本不符重新取值计算，不能把旧值拼上新版本。`--file` 需在线 Daemon，默认限 1 MiB；`--json` 受系统 argv 限制，含二次转义和外壳的整条 CLI 请求限 8 MiB。无法无损保留其余内容时停止，不截断、不直改库。维修后重新停写并完整复检。

确认新旧 `X-Kodex-Protocol` 不同并验证 426 版本门，同版切换，禁止混跑。重建运行时和客户端快照，复核后再恢复扫描。曾因 `RESPONSE_LIMIT` 停流的客户端须重载 Web 或重开 TUI，确认 G133 首帧和后续外部修改；单读不恢复旧订阅。提交后断连时只核对当前两层及版本，不自动重放。
