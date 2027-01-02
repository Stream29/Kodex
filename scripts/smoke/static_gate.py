"""U5 2A default offline static hard gate.

Closes P1-14 & P2-01:
- Uses `supervisor.run_capture_payload` for `helm template` so full rendered manifests are
  validated end-to-end (fails closed on overflow; NEVER truncates at 32 KiB).
- Requires PyYAML for live 2A YAML stream parsing (NO silent regex YAML fallback in live 2A).
- Enforces dual-Release matrix coverage (`kodex-infra` + `kodex-app`) AND verifies all 4 required
  L7 states (`b-only`, `dual-route`, `a-only`, `maintenance`) on the ISOLATED `kodex-app` matrix.
- Reconciles abnormal 2A temp directory leftovers (`kodex-e2e40-2a-*`) on startup using strict
  ownership/marker/UID checks, writes `.e2e40-owner` inside `try` via exclusive creation, and
  independently verifies zero residual after `finally` cleanup.
"""

from __future__ import annotations

import os
import re
import shutil
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

from .config import (
    RUN_ID_RE,
    ConfigError,
    SmokeConfig,
    StaticGateConfigSpec,
    build_clean_env,
    check_no_symlinks_in_ancestors,
)
from .ledger import (
    MonotonicDeadline,
    ProcessSupervisor,
    create_owned_private_dir_exclusive,
    generate_run_id,
    sanitize_error_code,
)

REQUIRED_L7_STAGES: tuple[str, ...] = ("b-only", "dual-route", "a-only", "maintenance")
REQUIRED_2A_CHARTS: frozenset[str] = frozenset({"kodex-infra", "kodex-app"})
MAX_RENDERED_MANIFEST_BYTES: int = 8 * 1024 * 1024  # 8 MiB hard payload budget (never truncated)

UNSUBSTITUTED_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("helm_template_open", re.compile(r"\{\{")),
    ("helm_template_close", re.compile(r"\}\}")),
    ("unsubstituted_env_var", re.compile(r"\$\{[A-Za-z_][A-Za-z0-9_]*\}")),
    ("caddy_env_placeholder", re.compile(r"\{\$[A-Za-z_][A-Za-z0-9_]*\}")),
    ("double_underscore_placeholder", re.compile(r"__[A-Z0-9][A-Z0-9_]*__")),
    ("placeholder_token", re.compile(r"<(?:PLACEHOLDER|CHANGE_ME|REPLACE_ME|TBD|TODO|DEADLINE_EPOCH)[A-Z0-9_-]*>", re.IGNORECASE)),
    ("change_me_literal", re.compile(r"\b(?:CHANGE_ME|REPLACE_ME|TODO_REPLACE)\b")),
)

DEFAULT_FORBIDDEN_PROD_MARKERS: tuple[str, ...] = (
    "kodex.stream0.top",
    "assets.kodex.stream0.top",
    "ghcr.io/stream29",
    "xiaoxin",
    "小新",
    "/etc/kodex-deploy",
    "/home/stream/.local/state/kodex-deploy",
)

TLS_PROD_LINE_RE = re.compile(
    r"^([ \t]*tls\s+)/run/secrets/tls/tls\.crt\s+/run/secrets/tls/tls\.key([ \t]*)$",
    re.MULTILINE,
)
L7_STAGE_HEADER_RE = re.compile(r'X-Kodex-L7-Stage\s+"(a-only|b-only|dual-route|maintenance)"')
_DIR_2A_NAME_RE = re.compile(r"^kodex-e2e40-2a-([0-9a-f]{32})$")
_CADDY_DEFAULT_SNI_RE = re.compile(r"(?m)(?:^|\{)\s*default_sni\s+([^\s#\}]+)")
_CADDY_TLS_SERVER_NAME_RE = re.compile(r"(?m)(?:^|\{)\s*tls_server_name\s+([^\s#\}]+)")
_CADDY_TRUSTED_PROXIES_ANY_RE = re.compile(r"(?m)(?:^|\{)\s*trusted_proxies\s+([^\r\n#\}]+)")
_CADDY_EDGE_IMPORT_RE = re.compile(r"(?m)(?:^|\{)\s*import\s+(edge_api|edge_bridge)\s+([^\s#\}]+)\s+(\d+)")
_CADDY_DYNAMIC_A_RE = re.compile(r"(?m)(?:^|\{)\s*dynamic\s+a\s+([^\s#\}]+)\s+(\d+)")
_CADDY_NAMED_MATCHER_RE = re.compile(r"^@([A-Za-z0-9_.-]+)$")
_CADDY_SNIPPET_HEADER_RE = re.compile(r"^\(([A-Za-z0-9_.-]+)\)$")


def _strip_caddy_comments(text: str) -> str:
    """Strip `#` comments outside double-quoted or backtick strings so comment docs do not mask real directives (P1-14)."""
    out_lines: list[str] = []
    for line in text.splitlines():
        in_dquote = False
        in_backtick = False
        escaped = False
        cut = len(line)
        for idx, ch in enumerate(line):
            if escaped:
                escaped = False
                continue
            if ch == "\\" and in_dquote:
                escaped = True
                continue
            if ch == '"' and not in_backtick:
                in_dquote = not in_dquote
                continue
            if ch == "`" and not in_dquote:
                in_backtick = not in_backtick
                continue
            if ch == "#" and not in_dquote and not in_backtick:
                cut = idx
                break
        out_lines.append(line[:cut])
    return "\n".join(out_lines)


def _tokenize_caddy_line(line: str) -> tuple[list[str], bool]:
    """Tokenize one comment-stripped Caddyfile line keeping quoted/backticked strings intact; returns `(tokens, malformed)`."""
    tokens: list[str] = []
    cur: list[str] = []
    in_dquote = False
    in_backtick = False
    escaped = False
    for ch in line:
        if escaped:
            cur.append(ch)
            escaped = False
            continue
        if ch == "\\" and in_dquote:
            cur.append(ch)
            escaped = True
            continue
        if ch == '"' and not in_backtick:
            in_dquote = not in_dquote
            cur.append(ch)
            continue
        if ch == "`" and not in_dquote:
            in_backtick = not in_backtick
            cur.append(ch)
            continue
        if not in_dquote and not in_backtick and ch.isspace():
            if cur:
                tokens.append("".join(cur))
                cur = []
            continue
        cur.append(ch)
    if in_dquote or in_backtick or escaped:
        return [], True
    if cur:
        tokens.append("".join(cur))
    return tokens, False


def extract_caddy_remote_ip_matchers(active_text: str) -> tuple[list[tuple[str, list[str]]], list[str]]:
    """Parse ALL Caddyfile `remote_ip` matchers across BOTH single-line (`@m remote_ip ...`) and multi-line/inline block (`@m { ... remote_ip ... }`) forms, failing closed on ANY unsupported `remote_ip` syntax (closes P1-14)."""
    parsed: list[tuple[str, list[str]]] = []
    errors: list[str] = []
    block_stack: list[str | None] = []
    unsupported_seen = False

    def _consume_statement(stmt_tokens: list[str], enclosing_matcher: str | None) -> None:
        nonlocal unsupported_seen
        if not stmt_tokens:
            return
        if stmt_tokens[-1] == "\\" or any(t.endswith("\\") and not t.startswith(('"', "`")) for t in stmt_tokens):
            if "remote_ip" in stmt_tokens:
                unsupported_seen = True
            return
        first = stmt_tokens[0]
        m_name = _CADDY_NAMED_MATCHER_RE.match(first)
        if m_name and len(stmt_tokens) >= 2 and stmt_tokens[1] == "remote_ip":
            args = stmt_tokens[2:]
            if not args or any(t in ("{", "}") for t in args):
                unsupported_seen = True
                return
            parsed.append((m_name.group(1), args))
            return
        if first == "remote_ip":
            args = stmt_tokens[1:]
            if enclosing_matcher is None or not args or any(t in ("{", "}") for t in args):
                unsupported_seen = True
                return
            parsed.append((enclosing_matcher, args))
            return
        if any(t == "remote_ip" for t in stmt_tokens):
            unsupported_seen = True

    for raw_line in active_text.splitlines():
        if not raw_line.strip():
            continue
        if raw_line.rstrip().endswith("\\") and re.search(r"\bremote_ip\b", raw_line):
            unsupported_seen = True
        tokens, malformed = _tokenize_caddy_line(raw_line)
        if malformed:
            if re.search(r"\bremote_ip\b", raw_line):
                unsupported_seen = True
            continue
        stmt: list[str] = []
        for tok in tokens:
            if tok == "{":
                if len(stmt) == 1 and _CADDY_NAMED_MATCHER_RE.match(stmt[0]):
                    block_stack.append(_CADDY_NAMED_MATCHER_RE.match(stmt[0]).group(1))  # type: ignore[union-attr]
                else:
                    if any(t == "remote_ip" for t in stmt):
                        unsupported_seen = True
                    block_stack.append(None)
                stmt = []
            elif tok == "}":
                _consume_statement(stmt, block_stack[-1] if block_stack else None)
                stmt = []
                if block_stack:
                    block_stack.pop()
                else:
                    unsupported_seen = True
            else:
                stmt.append(tok)
        _consume_statement(stmt, block_stack[-1] if block_stack else None)

    # Catch-all invariant: EVERY occurrence of `\bremote_ip\b` in comment-stripped Caddyfile MUST have been strictly parsed!
    raw_remote_ip_count = len(re.findall(r"\bremote_ip\b", active_text))
    if unsupported_seen or raw_remote_ip_count != len(parsed) or (block_stack and raw_remote_ip_count > 0):
        errors.append("caddyfile_unsupported_remote_ip_syntax")
    return parsed, errors


def extract_caddy_named_snippets(active_text: str) -> tuple[dict[str, list[list[str]]], list[str]]:
    """Parse top-level Caddyfile named snippets `(name) { ... }` into statement token lists, failing closed on duplicates, unbalanced braces, or malformed syntax (closes P1-14)."""
    snippets: dict[str, list[list[str]]] = {}
    errors: list[str] = []
    depth = 0
    current_snippet: str | None = None
    malformed_seen = False
    duplicate_seen = False

    def _record_stmt(stmt_tokens: list[str]) -> None:
        nonlocal malformed_seen
        if not stmt_tokens or current_snippet is None:
            return
        if stmt_tokens[-1] == "\\" or any(t.endswith("\\") and not t.startswith(('"', "`")) for t in stmt_tokens):
            malformed_seen = True
            return
        snippets[current_snippet].append(list(stmt_tokens))

    for raw_line in active_text.splitlines():
        if not raw_line.strip():
            continue
        if raw_line.rstrip().endswith("\\") and current_snippet is not None:
            malformed_seen = True
        tokens, line_malformed = _tokenize_caddy_line(raw_line)
        if line_malformed:
            malformed_seen = True
            continue
        stmt: list[str] = []
        for tok in tokens:
            if tok == "{":
                if depth == 0:
                    if len(stmt) == 1:
                        m_snip = _CADDY_SNIPPET_HEADER_RE.match(stmt[0])
                        if m_snip:
                            sname = m_snip.group(1)
                            if sname in snippets:
                                duplicate_seen = True
                                current_snippet = None
                            else:
                                snippets[sname] = []
                                current_snippet = sname
                    elif any(_CADDY_SNIPPET_HEADER_RE.match(t) for t in stmt):
                        malformed_seen = True
                        current_snippet = None
                else:
                    _record_stmt(stmt)
                depth += 1
                stmt = []
            elif tok == "}":
                _record_stmt(stmt)
                stmt = []
                if depth <= 0:
                    malformed_seen = True
                    current_snippet = None
                else:
                    depth -= 1
                    if depth == 0:
                        current_snippet = None
            else:
                stmt.append(tok)
        _record_stmt(stmt)

    if depth != 0 or malformed_seen:
        errors.append("caddyfile_snippet_binding_malformed")
    if duplicate_seen:
        errors.append("caddyfile_duplicate_snippet")
    return snippets, errors


def validate_caddy_upstream_snippet_bindings(
    active_text: str,
    *,
    stage: str,
    expected_namespace: str | None,
    expected_upstream_port: int,
) -> list[str]:
    """Verify exact per-snippet `(api)`/`(bridge)` upstream FQDN+port and `(edge_api)->api`, `(edge_bridge)->bridge` bindings (closes P1-14)."""
    errors: list[str] = []
    snippets, parse_errs = extract_caddy_named_snippets(active_text)
    errors.extend(parse_errs)

    api_fqdn = f"kodex-api-headless.{expected_namespace}.svc.cluster.local" if expected_namespace else None
    bridge_fqdn = f"kodex-bridge-headless.{expected_namespace}.svc.cluster.local" if expected_namespace else None

    if stage == "a-only":
        required_upstreams: dict[str, tuple[str, str | None]] = {"api": ("kodex-api-headless.", api_fqdn)}
        required_edges: dict[str, str] = {"edge_api": "api"}
        forbidden_snippets: set[str] = {"bridge", "edge_bridge"}
    elif stage == "b-only":
        required_upstreams = {"bridge": ("kodex-bridge-headless.", bridge_fqdn)}
        required_edges = {"edge_bridge": "bridge"}
        forbidden_snippets = {"api", "edge_api"}
    elif stage == "dual-route":
        required_upstreams = {
            "api": ("kodex-api-headless.", api_fqdn),
            "bridge": ("kodex-bridge-headless.", bridge_fqdn),
        }
        required_edges = {"edge_api": "api", "edge_bridge": "bridge"}
        forbidden_snippets = set()
    else:
        required_upstreams = {}
        required_edges = {}
        forbidden_snippets = {"api", "bridge", "edge_api", "edge_bridge"}

    for fname in sorted(forbidden_snippets):
        if fname in snippets:
            errors.append(f"caddyfile_unexpected_snippet:{fname}")

    parsed_upstream_dyn_count = 0
    for sname, (service_prefix, exact_fqdn) in required_upstreams.items():
        if sname not in snippets:
            errors.append(f"caddyfile_missing_{sname}_snippet")
            continue
        stmts = snippets[sname]
        dyn_entries: list[tuple[str, int]] = []
        snippet_malformed = False
        for stmt in stmts:
            if not stmt:
                continue
            head = stmt[0]
            if head == "dynamic":
                if len(stmt) == 4 and stmt[1] == "a" and stmt[3].isdigit():
                    dyn_entries.append((stmt[2].rstrip("."), int(stmt[3])))
                else:
                    snippet_malformed = True
            elif "dynamic" in stmt or head in ("import", "to"):
                snippet_malformed = True
        if snippet_malformed:
            errors.append("caddyfile_snippet_binding_malformed")
        parsed_upstream_dyn_count += len(dyn_entries)
        if len(dyn_entries) != 1:
            errors.append(f"caddyfile_{sname}_snippet_upstream_mismatch")
        else:
            host, port = dyn_entries[0]
            host_ok = (
                host == exact_fqdn
                if exact_fqdn is not None
                else (host.startswith(service_prefix) and host.endswith(".svc.cluster.local"))
            )
            if not host_ok or port != expected_upstream_port:
                errors.append(f"caddyfile_{sname}_snippet_upstream_mismatch")
                if port != expected_upstream_port:
                    errors.append("caddyfile_upstream_port_mismatch")

    raw_dyn_a_count = len(re.findall(r"\bdynamic\s+a\b", active_text))
    if raw_dyn_a_count != parsed_upstream_dyn_count:
        errors.append("caddyfile_upstream_outside_expected_snippet")

    for esname, expected_target in required_edges.items():
        if esname not in snippets:
            errors.append(f"caddyfile_missing_{esname}_snippet")
            continue
        stmts = snippets[esname]
        imports: list[str] = []
        has_reverse_proxy = False
        edge_malformed = False
        for stmt in stmts:
            if not stmt:
                continue
            head = stmt[0]
            if head == "reverse_proxy":
                if len(stmt) != 1:
                    edge_malformed = True
                else:
                    has_reverse_proxy = True
            elif head == "import":
                if len(stmt) != 2:
                    edge_malformed = True
                else:
                    imports.append(stmt[1])
            elif "import" in stmt or head in ("dynamic", "to") or "dynamic" in stmt:
                edge_malformed = True
        if edge_malformed:
            errors.append("caddyfile_edge_snippet_binding_malformed")
        if (not has_reverse_proxy) or imports != [expected_target]:
            errors.append(f"caddyfile_{esname}_binding_mismatch")

    return errors

CLUSTER_SCOPED_K8S_KINDS: frozenset[str] = frozenset(
    {
        "Namespace",
        "Node",
        "PersistentVolume",
        "StorageClass",
        "ClusterRole",
        "ClusterRoleBinding",
        "CustomResourceDefinition",
        "ValidatingAdmissionPolicy",
        "ValidatingAdmissionPolicyBinding",
        "PriorityClass",
    }
)


class StaticGateError(RuntimeError):
    """Raised when any U5 2A offline static gate check fails."""


@dataclass(frozen=True)
class ExtractedCaddyfile:
    source_label: str
    namespace: str
    stage: str | None
    content: str


def validate_tool_version_output(tool_name: str, expected_version: str, stdout: str) -> None:
    if not expected_version or not stdout:
        raise StaticGateError(f"tool_version_empty:{tool_name}")
    pattern = re.compile(rf"(?<![0-9.])v?{re.escape(expected_version)}(?![0-9.])")
    if not pattern.search(stdout):
        raise StaticGateError(f"tool_version_mismatch:{tool_name}")


def validate_required_l7_stages(observed_stages: Iterable[str]) -> list[str]:
    seen = set(observed_stages)
    missing = [s for s in REQUIRED_L7_STAGES if s not in seen]
    errors: list[str] = []
    if missing:
        errors.append(f"missing_l7_stages:{','.join(missing)}")
    unknown = sorted(s for s in seen if s not in REQUIRED_L7_STAGES)
    if unknown:
        errors.append(f"unexpected_l7_stages:{','.join(unknown)}")
    return errors


def verify_2a_matrix_coverage(
    *,
    validated_entries: Iterable[tuple[str, bool, Iterable[str]]] | None = None,
    validated_charts: Iterable[str] | None = None,
    isolated_l7_stages: Iterable[str] | None = None,
) -> list[str]:
    """Verify JOINT `(chart, isolated, l7_stages)` matrix coverage (closes P1-14 cross-matrix splicing)."""
    errors: list[str] = []
    if validated_entries is not None:
        isolated_charts: set[str] = set()
        isolated_app_stages: set[str] = set()
        for chart_name, is_isolated, stages in validated_entries:
            if is_isolated:
                isolated_charts.add(chart_name)
                if chart_name == "kodex-app":
                    for st in stages:
                        isolated_app_stages.add(st)
        for req in sorted(REQUIRED_2A_CHARTS):
            if req not in isolated_charts:
                errors.append(f"missing_isolated_chart_coverage:{req}")
        errors.extend(validate_required_l7_stages(isolated_app_stages))
        return errors

    charts_seen = set(validated_charts or ())
    for req in sorted(REQUIRED_2A_CHARTS):
        if req not in charts_seen:
            errors.append(f"missing_required_chart_coverage:{req}")
    errors.extend(validate_required_l7_stages(isolated_l7_stages or ()))
    return errors


def _parse_flow_mapping_stdlib(raw: str) -> dict[str, Any]:
    """Minimal stdlib YAML flow mapping parser `{k: v, nested: {a: b}}` for offline tests without PyYAML."""
    text = raw.strip()
    if not (text.startswith("{") and text.endswith("}")):
        return {}
    inner = text[1:-1].strip()
    if not inner:
        return {}
    items: list[str] = []
    cur: list[str] = []
    depth = 0
    in_q: str | None = None
    for ch in inner:
        if in_q:
            cur.append(ch)
            if ch == in_q:
                in_q = None
            continue
        if ch in ("'", '"'):
            in_q = ch
            cur.append(ch)
        elif ch in ("{", "["):
            depth += 1
            cur.append(ch)
        elif ch in ("}", "]"):
            depth = max(0, depth - 1)
            cur.append(ch)
        elif ch == "," and depth == 0:
            items.append("".join(cur).strip())
            cur = []
        else:
            cur.append(ch)
    if cur:
        items.append("".join(cur).strip())
    out: dict[str, Any] = {}
    for item in items:
        if ":" not in item:
            continue
        k, v = item.split(":", 1)
        key = k.strip().strip("'\"")
        val = v.strip()
        if val.startswith("{") and val.endswith("}"):
            out[key] = _parse_flow_mapping_stdlib(val)
        else:
            out[key] = val.strip("'\"")
    return out


def _parse_yaml_docs_stdlib_for_tests(rendered_yaml: str) -> list[dict[str, Any]]:
    """Stdlib YAML document parser covering block AND flow `metadata: {...}` mappings (tests only; live 2A requires PyYAML)."""
    docs_out: list[dict[str, Any]] = []
    raw_docs = re.split(r"(?m)^---\s*$", rendered_yaml)
    for raw_doc in raw_docs:
        if not raw_doc.strip():
            continue
        doc: dict[str, Any] = {}
        lines = raw_doc.splitlines()
        i = 0
        while i < len(lines):
            line = lines[i]
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                i += 1
                continue
            indent = len(line) - len(line.lstrip(" "))
            if indent == 0 and ":" in stripped:
                k, v = stripped.split(":", 1)
                key = k.strip().strip("'\"")
                val = v.strip()
                if val.startswith("{") and val.endswith("}"):
                    doc[key] = _parse_flow_mapping_stdlib(val)
                    i += 1
                elif val == "":
                    # Parse simple nested block section (`metadata`, `data`, `subjects`, etc.)
                    section: dict[str, Any] = {}
                    sub_list: list[Any] = []
                    i += 1
                    while i < len(lines):
                        sline = lines[i]
                        sstrip = sline.strip()
                        if not sstrip or sstrip.startswith("#"):
                            i += 1
                            continue
                        sindent = len(sline) - len(sline.lstrip(" "))
                        if sindent <= indent:
                            break
                        if sstrip.startswith("- "):
                            rest = sstrip[2:].strip()
                            if rest.startswith("{") and rest.endswith("}"):
                                sub_list.append(_parse_flow_mapping_stdlib(rest))
                                i += 1
                            elif ":" in rest:
                                item_d: dict[str, Any] = {}
                                ik, iv = rest.split(":", 1)
                                item_d[ik.strip().strip("'\"")] = iv.strip().strip("'\"")
                                i += 1
                                while i < len(lines):
                                    nline = lines[i]
                                    nstrip = nline.strip()
                                    if not nstrip or nstrip.startswith("#"):
                                        i += 1
                                        continue
                                    nindent = len(nline) - len(nline.lstrip(" "))
                                    if nindent <= sindent:
                                        break
                                    if ":" in nstrip:
                                        nk, nv = nstrip.split(":", 1)
                                        item_d[nk.strip().strip("'\"")] = nv.strip().strip("'\"")
                                    i += 1
                                sub_list.append(item_d)
                            else:
                                sub_list.append(rest.strip("'\""))
                                i += 1
                        elif ":" in sstrip:
                            sk, sv = sstrip.split(":", 1)
                            skey = sk.strip().strip("'\"")
                            sval = sv.strip()
                            if re.match(r"^\|[-+]?$", sval):
                                blk: list[str] = []
                                blk_indent: int | None = None
                                i += 1
                                while i < len(lines):
                                    bline = lines[i]
                                    bstrip = bline.lstrip(" ")
                                    bindent = len(bline) - len(bstrip)
                                    if not bstrip:
                                        blk.append("")
                                        i += 1
                                        continue
                                    if blk_indent is None:
                                        if bindent <= sindent:
                                            break
                                        blk_indent = bindent
                                    if bindent < blk_indent:
                                        break
                                    blk.append(bline[blk_indent:])
                                    i += 1
                                section[skey] = "\n".join(blk).rstrip() + "\n"
                            elif sval.startswith("{") and sval.endswith("}"):
                                section[skey] = _parse_flow_mapping_stdlib(sval)
                                i += 1
                            else:
                                section[skey] = sval.strip("'\"")
                                i += 1
                        else:
                            i += 1
                    doc[key] = sub_list if (sub_list and not section) else section
                else:
                    doc[key] = val.strip("'\"")
                    i += 1
            else:
                i += 1
        if doc:
            docs_out.append(doc)
    return docs_out


def parse_rendered_yaml_documents(
    rendered_yaml: str,
    *,
    require_pyyaml: bool = True,
) -> list[dict[str, Any]]:
    """Parse complete YAML stream into structured Kubernetes resource mappings (closes P1-14 flow-YAML blind spot)."""
    try:
        import yaml
    except ImportError as exc:
        if require_pyyaml:
            raise StaticGateError("pyyaml_required_for_2a_yaml_stream") from exc
        return _parse_yaml_docs_stdlib_for_tests(rendered_yaml)

    try:
        raw_docs = list(yaml.safe_load_all(rendered_yaml))
    except Exception as exc:
        raise StaticGateError("invalid_rendered_yaml_stream") from exc
    parsed: list[dict[str, Any]] = []
    for doc in raw_docs:
        if doc is None:
            continue
        if not isinstance(doc, Mapping):
            raise StaticGateError("invalid_rendered_yaml_document_not_mapping")
        parsed.append(dict(doc))
    return parsed


def extract_caddyfiles_from_yaml(
    rendered_yaml: str,
    *,
    source_label: str = "rendered",
    require_pyyaml: bool = True,
    parsed_docs: Sequence[Mapping[str, Any]] | None = None,
) -> list[ExtractedCaddyfile]:
    """Extract `ConfigMap/kodex-l7` `data.Caddyfile` from the SAME parsed YAML documents (closes P1-14)."""
    docs = (
        list(parsed_docs)
        if parsed_docs is not None
        else parse_rendered_yaml_documents(rendered_yaml, require_pyyaml=require_pyyaml)
    )
    extracted: list[ExtractedCaddyfile] = []
    for idx, doc in enumerate(docs):
        if not isinstance(doc, Mapping):
            continue
        if doc.get("kind") != "ConfigMap":
            continue
        meta = doc.get("metadata") or {}
        if not isinstance(meta, Mapping) or meta.get("name") != "kodex-l7":
            continue
        data = doc.get("data") or {}
        if not isinstance(data, Mapping):
            continue
        caddyfile = data.get("Caddyfile")
        if isinstance(caddyfile, str) and caddyfile.strip():
            st_match = L7_STAGE_HEADER_RE.search(caddyfile)
            ns_val = meta.get("namespace")
            extracted.append(
                ExtractedCaddyfile(
                    source_label=f"{source_label}#doc{idx}",
                    namespace=str(ns_val).strip() if isinstance(ns_val, str) else "",
                    stage=st_match.group(1) if st_match else None,
                    content=caddyfile,
                )
            )
    return extracted


def _collect_nested_namespace_values(obj: Any) -> list[str]:
    found: list[str] = []
    if isinstance(obj, Mapping):
        for k, v in obj.items():
            if k == "namespace" and isinstance(v, str):
                found.append(v.strip())
            else:
                found.extend(_collect_nested_namespace_values(v))
    elif isinstance(obj, (list, tuple)):
        for item in obj:
            found.extend(_collect_nested_namespace_values(item))
    return found


def scan_rendered_manifest_violations(
    rendered_yaml: str,
    *,
    expected_namespace: str,
    forbidden_markers: Sequence[str] = DEFAULT_FORBIDDEN_PROD_MARKERS,
    require_isolated_namespace: bool = True,
    require_pyyaml: bool = False,
    parsed_docs: Sequence[Mapping[str, Any]] | None = None,
) -> list[str]:
    """Scan full rendered manifests & parsed YAML objects for unsubstituted vars, prod residue & namespace leaks (P1-14)."""
    violations: list[str] = []
    if not rendered_yaml.strip():
        return ["empty_rendered_manifest"]

    for name, pat in UNSUBSTITUTED_PATTERNS:
        if pat.search(rendered_yaml):
            violations.append(f"unsubstituted_variable:{name}")

    all_markers = (
        set(DEFAULT_FORBIDDEN_PROD_MARKERS) | set(forbidden_markers)
        if require_isolated_namespace
        else set(forbidden_markers)
    )
    lower = rendered_yaml.lower()
    for marker in sorted(all_markers):
        if marker and marker.lower() in lower:
            violations.append("production_residue")
            break

    docs = (
        list(parsed_docs)
        if parsed_docs is not None
        else parse_rendered_yaml_documents(rendered_yaml, require_pyyaml=require_pyyaml)
    )
    if not docs:
        violations.append("empty_rendered_manifest")

    if require_isolated_namespace and expected_namespace != "kodex":
        ns_leaked = False
        for doc in docs:
            kind = str(doc.get("kind") or "")
            meta = doc.get("metadata")
            if not isinstance(meta, Mapping):
                violations.append("resource_missing_metadata")
                continue
            if kind == "Namespace":
                if meta.get("name") != expected_namespace:
                    ns_leaked = True
            elif kind and kind not in CLUSTER_SCOPED_K8S_KINDS:
                res_ns = meta.get("namespace")
                if not isinstance(res_ns, str) or not res_ns.strip():
                    violations.append("missing_resource_namespace")
                elif res_ns.strip() != expected_namespace:
                    ns_leaked = True
            for nested_ns in _collect_nested_namespace_values(doc):
                if nested_ns != expected_namespace:
                    ns_leaked = True
                    break
        if ns_leaked:
            violations.append("namespace_leak")
        if ".kodex.svc.cluster.local" in rendered_yaml or ".kodex.svc" in rendered_yaml:
            violations.append("service_dns_production_namespace_leak")

    return violations


def validate_caddyfile_stage_invariants(
    extracted: ExtractedCaddyfile,
    *,
    require_isolated: bool = True,
    forbidden_markers: Sequence[str] = DEFAULT_FORBIDDEN_PROD_MARKERS,
    expected_namespace: str | None = None,
    expected_isolated_sni: str | None = None,
    expected_isolated_trusted_proxy_cidr: str | None = None,
    expected_isolated_public_host: str | None = None,
    expected_isolated_public_port: int | None = 443,
    expected_upstream_port: int = 8443,
) -> list[str]:
    """Validate Caddyfile stage headers, namespace, pre-locked isolated SNI, complete trusted proxy/remote_ip sets, stage-exact upstreams & ports (P1-14)."""
    errors: list[str] = []
    text = extracted.content
    stage = extracted.stage
    if stage not in REQUIRED_L7_STAGES:
        return ["caddyfile_unknown_stage_header"]

    if expected_namespace is not None and extracted.namespace != expected_namespace:
        errors.append("caddyfile_namespace_mismatch")

    if not TLS_PROD_LINE_RE.search(text):
        errors.append("caddyfile_missing_original_tls_paths")

    active_text = _strip_caddy_comments(text)
    for name, pat in UNSUBSTITUTED_PATTERNS:
        if pat.search(active_text):
            errors.append(f"caddyfile_unsubstituted:{name}")

    if require_isolated:
        if not extracted.namespace or extracted.namespace == "kodex":
            errors.append("caddyfile_namespace_not_isolated")
        all_markers = set(DEFAULT_FORBIDDEN_PROD_MARKERS) | set(forbidden_markers)
        lower_text = text.lower()
        for marker in sorted(all_markers):
            if marker and marker.lower() in lower_text:
                errors.append("caddyfile_production_residue")
                break
        if ".kodex.svc.cluster.local" in text or ".kodex.svc" in text:
            errors.append("caddyfile_production_service_dns_leak")

        if expected_isolated_sni is not None:
            if not expected_isolated_sni:
                errors.append("caddyfile_missing_expected_isolated_sni")
            else:
                sni_matches = _CADDY_DEFAULT_SNI_RE.findall(active_text)
                if sni_matches != [expected_isolated_sni]:
                    errors.append("caddyfile_isolated_sni_mismatch")
                tls_names = _CADDY_TLS_SERVER_NAME_RE.findall(active_text)
                if any(t != expected_isolated_sni for t in tls_names):
                    errors.append("caddyfile_tls_server_name_mismatch")
                if stage in ("a-only", "b-only", "dual-route") and not tls_names:
                    errors.append("caddyfile_missing_tls_server_name")

        if expected_isolated_trusted_proxy_cidr is not None:
            if not expected_isolated_trusted_proxy_cidr:
                errors.append("caddyfile_missing_expected_isolated_proxy_cidr")
            else:
                # P1-14: Inspect ALL tokens on EVERY `trusted_proxies` directive (rejecting block/extra tokens!).
                proxy_lines = _CADDY_TRUSTED_PROXIES_ANY_RE.findall(active_text)
                raw_tp_count = len(re.findall(r"\btrusted_proxies\b", active_text))
                if len(proxy_lines) != 1 or raw_tp_count != 1 or "{" in proxy_lines[0]:
                    errors.append("caddyfile_trusted_proxy_cidr_mismatch")
                else:
                    proxy_tokens = proxy_lines[0].strip().split()
                    if len(proxy_tokens) < 2 or proxy_tokens[0] != "static" or proxy_tokens[1:] != [expected_isolated_trusted_proxy_cidr]:
                        errors.append("caddyfile_trusted_proxy_cidr_mismatch")

                # P1-14: Parse ALL single-line AND multi-line block `remote_ip` matchers; reject unsupported syntax or ANY extra CIDR!
                remote_ip_matchers, remote_ip_parse_errs = extract_caddy_remote_ip_matchers(active_text)
                if remote_ip_parse_errs:
                    errors.extend(remote_ip_parse_errs)
                ecs_lines = [toks for matcher, toks in remote_ip_matchers if matcher == "ecs"]
                all_remote_ip_token_lists = [toks for _matcher, toks in remote_ip_matchers]
                if len(ecs_lines) != 1 or any(toks != [expected_isolated_trusted_proxy_cidr] for toks in all_remote_ip_token_lists):
                    errors.append("caddyfile_remote_ip_cidr_mismatch")

        exp_pub_host = expected_isolated_public_host or expected_isolated_sni
        edge_imports = _CADDY_EDGE_IMPORT_RE.findall(active_text)
        raw_edge_import_count = len(re.findall(r"\bimport\s+edge_(?:api|bridge)\b", active_text))
        if raw_edge_import_count != len(edge_imports):
            errors.append("caddyfile_edge_import_malformed")
        if stage in ("a-only", "b-only", "dual-route") and not edge_imports:
            errors.append("caddyfile_missing_edge_import")
        if stage == "maintenance" and edge_imports:
            errors.append("caddyfile_maintenance_unexpected_edge_import")
        if exp_pub_host and any(host != exp_pub_host for _kind, host, _port in edge_imports):
            errors.append("caddyfile_edge_public_host_mismatch")
        if expected_isolated_public_port is not None and any(int(port) != expected_isolated_public_port for _kind, _host, port in edge_imports):
            errors.append("caddyfile_edge_public_port_mismatch")
        edge_kinds = {kind for kind, _host, _port in edge_imports}
        if stage == "a-only" and edge_kinds and edge_kinds != {"edge_api"}:
            errors.append("caddyfile_edge_import_stage_mismatch")
        elif stage == "b-only" and edge_kinds and edge_kinds != {"edge_bridge"}:
            errors.append("caddyfile_edge_import_stage_mismatch")
        elif stage == "dual-route" and edge_kinds and edge_kinds != {"edge_api", "edge_bridge"}:
            errors.append("caddyfile_edge_import_stage_mismatch")

        dyn_hosts = _CADDY_DYNAMIC_A_RE.findall(active_text)
        raw_dyn_a_count = len(re.findall(r"\bdynamic\s+a\b", active_text))
        if raw_dyn_a_count != len(dyn_hosts):
            errors.append("caddyfile_dynamic_upstream_malformed")
        if stage in ("a-only", "b-only", "dual-route") and not dyn_hosts:
            errors.append("caddyfile_missing_dynamic_upstream")
        if stage == "maintenance" and dyn_hosts:
            errors.append("caddyfile_maintenance_unexpected_upstream")
        if any(int(port) != expected_upstream_port for _host, port in dyn_hosts):
            errors.append("caddyfile_upstream_port_mismatch")
        if expected_namespace:
            expected_suffix = f".{expected_namespace}.svc.cluster.local"
            norm_dyn_hosts = [h.rstrip(".") for h, _port in dyn_hosts]
            if any(not h.endswith(expected_suffix) or len(h) <= len(expected_suffix) for h in norm_dyn_hosts):
                errors.append("caddyfile_upstream_namespace_mismatch")
            # P1-14: Verify exact stage-required API/Bridge headless service identities (NEVER just namespace suffix!).
            api_fqdn = f"kodex-api-headless.{expected_namespace}.svc.cluster.local"
            bridge_fqdn = f"kodex-bridge-headless.{expected_namespace}.svc.cluster.local"
            observed_host_set = set(norm_dyn_hosts)
            if stage == "a-only":
                if any(h != api_fqdn for h in norm_dyn_hosts):
                    errors.append("caddyfile_upstream_service_mismatch")
                if api_fqdn not in observed_host_set:
                    errors.append("caddyfile_a_only_missing_api_upstream")
            elif stage == "b-only":
                if any(h != bridge_fqdn for h in norm_dyn_hosts):
                    errors.append("caddyfile_upstream_service_mismatch")
                if bridge_fqdn not in observed_host_set:
                    errors.append("caddyfile_b_only_missing_bridge_upstream")
            elif stage == "dual-route":
                if any(h not in (api_fqdn, bridge_fqdn) for h in norm_dyn_hosts):
                    errors.append("caddyfile_upstream_service_mismatch")
                if api_fqdn not in observed_host_set:
                    errors.append("caddyfile_dual_route_missing_api_upstream")
                if bridge_fqdn not in observed_host_set:
                    errors.append("caddyfile_dual_route_missing_bridge_upstream")

    # P1-14: Always verify scoped `(api)`/`(bridge)` upstream FQDN+port and `(edge_api)->api` / `(edge_bridge)->bridge` bindings!
    binding_errs = validate_caddy_upstream_snippet_bindings(
        active_text,
        stage=stage,
        expected_namespace=expected_namespace,
        expected_upstream_port=expected_upstream_port,
    )
    for err in binding_errs:
        if err not in errors:
            errors.append(err)

    if "admin off" not in text or "auto_https off" not in text:
        errors.append("caddyfile_missing_admin_or_auto_https_off")

    if stage == "b-only":
        if "import edge_bridge" not in text or "import bridge" not in text:
            errors.append("caddyfile_b_only_missing_bridge")
        if 'X-Kodex-L7-Bridge-Deadline "0"' not in text:
            errors.append("caddyfile_b_only_deadline_not_zero")
    elif stage == "a-only":
        if "import edge_api" not in text or "import api" not in text:
            errors.append("caddyfile_a_only_missing_api")
        if 'X-Kodex-L7-Bridge-Deadline "0"' not in text:
            errors.append("caddyfile_a_only_deadline_not_zero")
    elif stage == "dual-route":
        for token in (
            "time.now.unix",
            "X-Kodex-Protocol",
            "/agent/v1/connect",
            "/healthz",
            "import edge_bridge",
            "import edge_api",
        ):
            if token not in text:
                errors.append("caddyfile_dual_route_missing_token")
                break
        dl_match = re.search(r'X-Kodex-L7-Bridge-Deadline\s+"(\d+)"', text)
        if not dl_match or int(dl_match.group(1)) <= 0:
            errors.append("caddyfile_dual_route_deadline_non_positive")
    elif stage == "maintenance":
        if "respond" not in text or "503" not in text or 'respond "ok" 200' not in text:
            errors.append("caddyfile_maintenance_missing_503_or_probe_200")
        if 'X-Kodex-L7-Bridge-Deadline "0"' not in text:
            errors.append("caddyfile_maintenance_deadline_not_zero")
    return errors


def rewrite_caddyfile_tls_for_validate(caddyfile: str, cert_path: Path, key_path: Path) -> str:
    if not cert_path.is_absolute() or not key_path.is_absolute():
        raise StaticGateError("ephemeral_tls_paths_not_absolute")
    updated, count = TLS_PROD_LINE_RE.subn(rf"\g<1>{cert_path} {key_path}\g<2>", caddyfile)
    if count != 1:
        raise StaticGateError("caddyfile_tls_line_count_not_1")
    return updated


def reconcile_2a_leftovers(private_root: Path, *, expected_uid: int) -> tuple[bool, list[str]]:
    """Reconcile abnormal `kodex-e2e40-2a-<r>` leftovers under `private_root` with strict ownership proof (P2-01)."""
    if not private_root.exists():
        return True, []
    check_no_symlinks_in_ancestors(private_root)
    errors: list[str] = []
    for entry in sorted(private_root.iterdir()):
        m = _DIR_2A_NAME_RE.match(entry.name)
        if not m:
            continue
        rid = m.group(1)
        if entry.is_symlink() or not entry.is_dir():
            errors.append("2a_leftover_not_real_dir")
            continue
        st = os.lstat(entry)
        if st.st_uid != expected_uid:
            errors.append("2a_leftover_owner_uid_mismatch")
            continue
        marker_file = entry / ".e2e40-owner"
        if marker_file.is_symlink() or not marker_file.is_file():
            errors.append("2a_leftover_missing_owner_marker")
            continue
        mst = os.lstat(marker_file)
        if mst.st_uid != expected_uid:
            errors.append("2a_leftover_marker_uid_mismatch")
            continue
        expected_marker = f"kodex-e2e40:2a:{rid}"
        if marker_file.read_text(encoding="utf-8").strip() != expected_marker:
            errors.append("2a_leftover_marker_mismatch")
            continue
        shutil.rmtree(entry, ignore_errors=False)
        if entry.exists():
            errors.append("2a_leftover_still_exists")
    return (len(errors) == 0), errors


def _ensure_ephemeral_self_signed_tls(
    *,
    tmp_dir: Path,
    openssl_path: Path | None,
    clean_env: Mapping[str, str],
    supervisor: ProcessSupervisor,
) -> tuple[Path, Path]:
    cert_path = tmp_dir / "ephemeral.crt"
    key_path = tmp_dir / "ephemeral.key"
    if openssl_path is None or not openssl_path.is_file():
        raise StaticGateError("openssl_binary_missing")
    rc, _o, _err = supervisor.run_bounded(
        [
            str(openssl_path),
            "req",
            "-x509",
            "-newkey",
            "ec",
            "-pkeyopt",
            "ec_paramgen_curve:prime256v1",
            "-nodes",
            "-keyout",
            str(key_path),
            "-out",
            str(cert_path),
            "-days",
            "1",
            "-subj",
            "/CN=kodex-smoke-2a.invalid",
        ],
        env=clean_env,
        cwd=tmp_dir,
        timeout_seconds=5.0,
    )
    if rc != 0:
        raise StaticGateError(f"openssl_ephemeral_cert_failed:rc_{rc}")
    os.chmod(key_path, 0o600)
    os.chmod(cert_path, 0o600)
    return cert_path, key_path


def run_stage_2a(
    *,
    cfg: SmokeConfig,
    supervisor: ProcessSupervisor,
    deadline: MonotonicDeadline,
    run_id: str | None = None,
) -> dict[str, Any]:
    """Execute U5 2A offline static hard gate with leftover reconciliation & full-payload validation."""
    if cfg.static_gate is None:
        raise ConfigError("missing_required_config:static_gate")
    sg: StaticGateConfigSpec = cfg.static_gate
    rid = run_id or generate_run_id()
    if not RUN_ID_RE.match(rid):
        raise ConfigError("invalid_2a_run_id")

    expected_uid = cfg.allowed_uid if cfg.allowed_uid is not None else os.getuid()
    if not cfg.private_root.exists():
        os.mkdir(str(cfg.private_root), 0o700)
    os.chmod(cfg.private_root, 0o700)

    # P2-01: Reconcile any abnormal 2A leftover directories BEFORE creating a new 2A temp dir.
    ok_leftovers, leftover_errs = reconcile_2a_leftovers(cfg.private_root, expected_uid=expected_uid)
    if not ok_leftovers:
        raise StaticGateError(f"2a_unverified_leftovers:{leftover_errs[0]}")

    tmp_root = cfg.private_root / f"kodex-e2e40-2a-{rid}"
    expected_2a_marker = f"kodex-e2e40:2a:{rid}"
    created_dev_ino: str | None = None
    primary_exc: BaseException | None = None
    try:
        # P2-01: Exclusive creation + `.e2e40-owner` INSIDE `try`; record `dev:ino` so `finally` ONLY deletes what we created!
        created_dev_ino, _extra_id = create_owned_private_dir_exclusive(
            tmp_root,
            private_root=cfg.private_root,
            expected_uid=expected_uid,
            marker=expected_2a_marker,
        )
        clean_env = build_clean_env(
            None,
            home_dir=tmp_root / "home",
            kodex_home=tmp_root / "kodex_home",
            auth_config=tmp_root / "kodex_home" / "auth.yml",
            xdg_config=tmp_root / "xdg_config",
            xdg_cache=tmp_root / "xdg_cache",
            xdg_data=tmp_root / "xdg_data",
            tmp_dir=tmp_root / "tmp",
            role="static_2a",
            allow_insecure_loopback=False,
            extra={
                "HELM_DRIVER": "configmap",
                "HELM_PLUGINS": str(tmp_root / "empty_helm_plugins"),
                "HELM_REPOSITORY_CONFIG": str(tmp_root / "empty_repos.yaml"),
                "HELM_REPOSITORY_CACHE": str(tmp_root / "empty_cache"),
            },
        )
        for d in (
            tmp_root / "home",
            tmp_root / "kodex_home",
            tmp_root / "xdg_config",
            tmp_root / "xdg_cache",
            tmp_root / "xdg_data",
            tmp_root / "tmp",
            tmp_root / "empty_helm_plugins",
            tmp_root / "empty_cache",
        ):
            os.mkdir(str(d), 0o700)

        for tool, ver_args in (
            (sg.helm_tool, ["version", "--short"]),
            (sg.kubeconform_tool, ["-v"]),
            (sg.caddy_tool, ["version"]),
        ):
            if not tool.path.is_file():
                raise StaticGateError(f"2a_tool_missing:{tool.name}")
            rc, out, _err = supervisor.run_bounded(
                [str(tool.path), *ver_args],
                env=clean_env,
                cwd=tmp_root,
                timeout_seconds=min(5.0, deadline.check_work(f"2a_version_{tool.name}")),
            )
            if rc != 0:
                raise StaticGateError(f"2a_tool_version_failed:{tool.name}")
            validate_tool_version_output(tool.name, tool.expected_version, out)

        if not sg.local_schema_dir.is_dir():
            raise StaticGateError("2a_local_schema_dir_missing")
        if not sg.release_matrices:
            raise StaticGateError("2a_release_matrices_empty")

        cert_path, key_path = _ensure_ephemeral_self_signed_tls(
            tmp_dir=tmp_root,
            openssl_path=sg.openssl_tool.path if sg.openssl_tool else None,
            clean_env=clean_env,
            supervisor=supervisor,
        )

        validated_entries: list[tuple[str, bool, tuple[str, ...]]] = []
        validated_charts: set[str] = set()
        isolated_l7_stages: set[str] = set()
        validated_cases = 0

        for idx, entry in enumerate(sg.release_matrices):
            chart_rel = str(entry.get("chart") or "")
            release_name = str(entry.get("release_name") or f"smoke-{idx}")
            values_files = [str(v) for v in (entry.get("values_files") or [])]
            set_overrides = [str(s) for s in (entry.get("set") or [])]
            expect_isolated = entry.get("isolated", True)
            if not isinstance(expect_isolated, bool):
                raise StaticGateError("2a_matrix_isolated_not_bool")
            chart_dir = sg.helm_chart_root / chart_rel
            if not chart_dir.is_dir():
                raise StaticGateError(f"2a_chart_dir_missing:{Path(chart_rel).name}")

            val_args: list[str] = []
            for vf in values_files:
                vp = Path(vf) if os.path.isabs(vf) else (sg.helm_chart_root / vf)
                if not vp.is_file():
                    raise StaticGateError(f"2a_values_file_missing:{vp.name}")
                val_args.extend(["-f", str(vp)])
            for ov in set_overrides:
                val_args.extend(["--set", ov])

            rc_l, _ol, _el = supervisor.run_bounded(
                [str(sg.helm_tool.path), "lint", "--strict", str(chart_dir), *val_args],
                env=clean_env,
                cwd=tmp_root,
                timeout_seconds=min(5.0, deadline.check_work(f"2a_lint_{release_name}")),
            )
            if rc_l != 0:
                raise StaticGateError(f"2a_helm_lint_failed:{release_name}")

            # P1-14: Capture FULL rendered YAML payload (NEVER silently truncated at 32 KiB!).
            rc_t, rendered, _et = supervisor.run_capture_payload(
                [
                    str(sg.helm_tool.path),
                    "template",
                    release_name,
                    str(chart_dir),
                    "--namespace",
                    sg.isolated_namespace if expect_isolated else "kodex",
                    "--kube-version",
                    sg.k8s_version,
                    *val_args,
                ],
                env=clean_env,
                cwd=tmp_root,
                timeout_seconds=min(5.0, deadline.check_work(f"2a_template_{release_name}")),
                max_stdout_bytes=MAX_RENDERED_MANIFEST_BYTES,
            )
            if rc_t != 0:
                raise StaticGateError(f"2a_helm_template_failed:{release_name}")

            rendered_file = tmp_root / f"rendered_{idx}_{release_name}.yaml"
            rendered_file.write_text(rendered, encoding="utf-8")
            rc_k, _ok, _ek = supervisor.run_bounded(
                [
                    str(sg.kubeconform_tool.path),
                    "-strict",
                    "-kubernetes-version",
                    sg.k8s_version,
                    "-schema-location",
                    f"{sg.local_schema_dir}/{{{{ .NormalizedKubernetesVersion }}}}-standalone{{{{ .StrictSuffix }}}}/{{{{ .ResourceKind }}}}{{{{ .KindSuffix }}}}.json",
                    str(rendered_file),
                ],
                env=clean_env,
                cwd=tmp_root,
                timeout_seconds=min(5.0, deadline.check_work(f"2a_kubeconform_{release_name}")),
            )
            if rc_k != 0:
                raise StaticGateError(f"2a_kubeconform_failed:{release_name}")

            expected_ns = sg.isolated_namespace if expect_isolated else "kodex"
            parsed_docs = parse_rendered_yaml_documents(rendered, require_pyyaml=True)
            violations = scan_rendered_manifest_violations(
                rendered,
                expected_namespace=expected_ns,
                forbidden_markers=sg.forbidden_markers if expect_isolated else (),
                require_isolated_namespace=expect_isolated,
                require_pyyaml=True,
                parsed_docs=parsed_docs,
            )
            if violations:
                raise StaticGateError(f"2a_manifest_violation:{violations[0]}")

            extracted_list = extract_caddyfiles_from_yaml(
                rendered,
                source_label=release_name,
                require_pyyaml=True,
                parsed_docs=parsed_docs,
            )
            case_stages: list[str] = []
            for extracted in extracted_list:
                stage_errs = validate_caddyfile_stage_invariants(
                    extracted,
                    require_isolated=expect_isolated,
                    forbidden_markers=sg.forbidden_markers if expect_isolated else (),
                    expected_namespace=expected_ns,
                    expected_isolated_sni=sg.expected_isolated_sni if expect_isolated else None,
                    expected_isolated_trusted_proxy_cidr=sg.expected_isolated_trusted_proxy_cidr if expect_isolated else None,
                    expected_isolated_public_host=sg.expected_isolated_public_host if expect_isolated else None,
                    expected_isolated_public_port=sg.expected_isolated_public_port if expect_isolated else None,
                    expected_upstream_port=sg.expected_upstream_port,
                )
                if stage_errs:
                    raise StaticGateError(f"2a_caddyfile_invalid:{stage_errs[0]}")
                assert extracted.stage is not None
                rewritten = rewrite_caddyfile_tls_for_validate(extracted.content, cert_path, key_path)
                caddy_tmp = tmp_root / f"Caddyfile_{idx}_{extracted.stage}"
                caddy_tmp.write_text(rewritten, encoding="utf-8")
                rc_c, _oc, _ec = supervisor.run_bounded(
                    [
                        str(sg.caddy_tool.path),
                        "validate",
                        "--config",
                        str(caddy_tmp),
                        "--adapter",
                        "caddyfile",
                    ],
                    env=clean_env,
                    cwd=tmp_root,
                    timeout_seconds=min(5.0, deadline.check_work(f"2a_caddy_{extracted.stage}")),
                )
                if rc_c != 0:
                    raise StaticGateError(f"2a_caddy_validate_failed:{extracted.stage}")
                case_stages.append(extracted.stage)
                if expect_isolated and Path(chart_rel).name == "kodex-app":
                    isolated_l7_stages.add(extracted.stage)

            chart_name = Path(chart_rel).name
            validated_entries.append((chart_name, expect_isolated, tuple(case_stages)))
            validated_charts.add(chart_name)
            validated_cases += 1

        coverage_errors = verify_2a_matrix_coverage(validated_entries=validated_entries)
        if coverage_errors:
            raise StaticGateError(coverage_errors[0])

        return {
            "validated_matrix_cases": validated_cases,
            "validated_charts": sorted(validated_charts),
            "validated_l7_stages": sorted(isolated_l7_stages),
            "verification_limits": [
                "2a_offline_static_gate_does_not_prove_k8s_server_admission_or_live_traffic_routing"
            ],
        }
    except BaseException as exc:
        primary_exc = exc
        raise
    finally:
        cleanup_err: str | None = None
        # P2-01: ONLY remove `tmp_root` if THIS run exclusively created it AND dev:ino/UID/marker still match!
        if created_dev_ino is not None and tmp_root.exists():
            try:
                if tmp_root.is_symlink():
                    cleanup_err = "2a_tmp_became_symlink"
                else:
                    st = os.lstat(tmp_root)
                    obs_dev_ino = f"{st.st_dev}:{st.st_ino}"
                    marker_file = tmp_root / ".e2e40-owner"
                    if obs_dev_ino != created_dev_ino or st.st_uid != expected_uid:
                        cleanup_err = "2a_tmp_identity_drifted_before_cleanup"
                    elif marker_file.is_symlink() or not marker_file.is_file() or marker_file.read_text(encoding="utf-8").strip() != expected_2a_marker:
                        cleanup_err = "2a_tmp_marker_drifted_before_cleanup"
                    else:
                        shutil.rmtree(tmp_root, ignore_errors=False)
                        if tmp_root.exists():
                            cleanup_err = "2a_tmp_still_exists_after_rmtree"
            except Exception as exc:
                cleanup_err = sanitize_error_code(exc, fallback="2a_tmp_cleanup_failed")
        if cleanup_err is not None:
            if primary_exc is not None:
                raise StaticGateError(f"2a_primary_and_cleanup_failed:{cleanup_err}") from primary_exc
            raise StaticGateError(cleanup_err)
