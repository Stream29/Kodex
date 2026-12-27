# History cost accounting — disposable synthetic database only

This is not a production query or a retention policy. Preserve every observable
prefix. Logs affect usage and recovery; removing even an empty pending snapshot
can resurrect work. Compaction is not deletion. A branch can copy a prefix again.
TOAST, same-device partitioning and object references do not by themselves reclaim
space while preserving SQL JSON paths, replay, permissions and independent forks.

Freeze a synthetic input manifest **before** loading: at most 10,000 rows total
including generated parts and forks, at most 64 MiB encoded input. Reject larger
or unverified inputs. Use only a disposable PG17 fixture, one explicit schema,
one Agent and an inclusive bounded head per query. In `psql` bind `fixture_schema`,
`fixture_agent` and `fixture_head` to that manifest. Use the least privileged
existing application writer in a read-only transaction, not a superuser or a
change to the user-facing SQL role. Output aggregates only.

```sql
BEGIN READ ONLY;
SET LOCAL statement_timeout = '5s';
SET LOCAL search_path = pg_catalog;
WITH parts AS (
  SELECT commit_type, payload->>'type' AS leaf, commit_index,
         pg_column_size(payload) AS stored, octet_length(payload::text) AS encoded,
         CASE WHEN commit_type = 'Snapshot.PendingTools' THEN
           (SELECT CASE WHEN count(*) = 0 THEN 'empty'
                        WHEN bool_and(item->>'type' = 'acp_tool_call') THEN 'acp'
                        WHEN bool_and(item->>'type' IS DISTINCT FROM 'acp_tool_call') THEN 'other'
                        ELSE 'mixed' END
            FROM jsonb_array_elements(payload->'items') AS items(item))
         END AS pending
  FROM :"fixture_schema".agent_commits
  WHERE agent_id = :'fixture_agent'::integer AND commit_index BETWEEN 1 AND :'fixture_head'::bigint
)
SELECT commit_type, leaf, pending, count(*) AS rows, count(DISTINCT commit_index) AS groups,
       sum(stored) AS column_bytes, sum(encoded) AS json_text_bytes,
       count(*) FILTER (WHERE encoded <= 1024) AS le_1k,
       count(*) FILTER (WHERE encoded > 1024 AND encoded <= 2048) AS to_2k,
       count(*) FILTER (WHERE encoded > 2048 AND encoded <= 65536) AS to_64k,
       count(*) FILTER (WHERE encoded > 65536) AS gt_64k,
       avg((encoded > 65536)::integer) AS large_row_share,
       coalesce(sum(encoded) FILTER (WHERE encoded > 65536), 0)::numeric / sum(encoded) AS large_byte_share
FROM parts GROUP BY GROUPING SETS ((commit_type, leaf, pending), ())
ORDER BY 1, 2, 3;

SELECT pg_relation_size(c.oid) AS heap_main, pg_indexes_size(c.oid) AS heap_indexes,
       pg_total_relation_size(nullif(c.reltoastrelid, 0)) AS toast_with_indexes,
       pg_total_relation_size(c.oid) AS total, s.n_dead_tup, s.last_autovacuum,
       pg_current_wal_insert_lsn() AS wal_position
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_stat_all_tables s ON s.relid = c.oid
WHERE n.nspname = :'fixture_schema' AND c.relname = 'agent_commits' AND c.relkind = 'r';
COMMIT;
```

Use the grand total, not the sum of per-leaf group counts. Report rows, column
and text bytes per group and per completed tool (independent manifest count,
N/A if zero). Compare short/long arguments, repetitive/high-entropy results,
individual/batched settlements, changed/identical ACP projections, cuts and
forks. For `n` ordinary one-at-a-time settlements the initial snapshot plus `n`
replacements can encode `n(n+1)/2` pending entries, including a final empty row;
`m` ACP changes of width `k` can copy `mk` entries. Neither estimate gives a
deletion budget. The 64 KiB boundary is a measurement bin, not an offload rule.

Record the second query in separate short snapshots before and after normal
synthetic revert and tree deletion, after autovacuum and after equal-size
rewrites through the normal writer. Report elapsed time, sampled lock waits,
peak disk and inode use, `pg_wal_lsn_diff` between positions (cluster-wide),
stats lag and concurrent activity. Do not hold a snapshot across cleanup.
Distinguish logical removal, reusable dead space and bytes actually returned
to the filesystem. No `FULL`, forced rewrite or new cleanup job. Column widths
and text sizes are not physical savings; never extrapolate a synthetic mix to
live tenants. Record missing observations as unknown.
