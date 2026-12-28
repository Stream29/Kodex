#!/usr/bin/env python3
"""
Kodex shared-settings workspace manual-mapping & verification tool (keeps schema v32).

Python 3.9+ stdlib + psql only (no external packages, no network, no Redis connection).
Does NOT bump schema_version (remains v32), alter DDL/grants/RLS, guess mappings,
clear values, dual-write, or touch historical import scripts.

Subcommands:
  export  Export legacy shared-settings rows into an editable mode-0600 mapping template.
          Accepts either --input-snapshot (synthetic/offline JSON) or PostgreSQL flags
          (REPEATABLE READ READ ONLY, always ROLLBACK).
  check   Validate a filled mapping against --input-snapshot or PostgreSQL (read-only),
          enforcing zero missing mappings, tenant-rejection reuse, orphan-rejection
          preservation, no conflicts/collisions, path/ownership rules, unrelated-patch
          invariance, and the exact 1 MiB BusinessJson wire budget. Optionally writes
          the migrated synthetic snapshot via --output-snapshot.
  apply   PostgreSQL only. Validates the filled mapping under READ COMMITTED with table
          locks (schema_version=32 unchanged). Default is dry-run (always ROLLBACK);
          pass --apply to commit updates in one transaction and increment revision only
          for modified rows. Emits exit code 3 on uncertain COMMIT outcome.
  verify  Independently verify that every row in --input-snapshot or PostgreSQL (read-only)
          has zero legacy residues (no defaultEnvironment, no string directory entries),
          strictly decodes under the target contract, and fits within 1 MiB BusinessJson.

Exit codes:
  0  Success (export written, check/verify passed, dry-run rolled back, or apply committed)
  1  Usage, I/O, JSON syntax, SQL, ownership, or schema error (rolled back if DB open)
  2  Validation or migration gate blocked (rolled back if DB open)
  3  Uncertain COMMIT outcome on apply (keep writers stopped and inspect DB before retry)

Reconciliation reports (--report-json) and stderr emit only opaque coordinates, counts,
digests, and reason codes — never raw paths, display names, settings payloads, or secrets.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
from typing import Any, Callable, Dict, List, Optional, Sequence, Set, Tuple


SCHEMA_VERSION = 32
SNAPSHOT_FORMAT = "kodex-shared-settings-snapshot-v1"
MAPPING_FORMAT = "kodex-shared-settings-cwd-mapping-v1"
SHARED_SETTINGS_LAYER_MAX_BYTES = 1024 * 1024
LONG_MAX = (1 << 63) - 1

DURATION_RE = re.compile(r"^[0-9]+(ms|s|min)$")
ZERO_OR_DURATION_RE = re.compile(r"^(0|[0-9]+(ms|s|min))$")
HEX_RE = re.compile(r"^[0-9a-fA-F]*$")
UNC_PREFIX_RE = re.compile(r"^\\\\[^\\/]+[\\/][^\\/]+")
SENTINEL_PREFIX = "__KODEX_WS_MIG_END_"

# Matches Kotlin/JVM Char.isWhitespace() as used in scripts/maintenance/v21-to-v22.sql.
KOTLIN_WHITESPACE: Set[str] = {
    "\t", "\n", "\x0b", "\x0c", "\r",
    "\x1c", "\x1d", "\x1e", "\x1f", " ",
    "\xa0", "\u1680",
    "\u2000", "\u2001", "\u2002", "\u2003", "\u2004", "\u2005",
    "\u2006", "\u2007", "\u2008", "\u2009", "\u200a",
    "\u2028", "\u2029", "\u202f", "\u205f", "\u3000",
}

KNOWN_NEW_LINE_KEYS: Set[str] = {"shift_enter", "enter"}
KNOWN_EFFORTS: Set[str] = {"none", "minimal", "low", "medium", "high", "xhigh", "max", "auto"}
SPECIAL_TIERS: Set[str] = {"priority", "flex", "ultrafast"}
LEGACY_TIERS: Set[str] = {"default", "priority", "flex", "ultrafast"}
CHOICE_TYPES: Set[str] = {"default", "unset", "set"}

COMMON_PATCH_KEYS: Set[str] = {
    "newLineKey",
    "defaultRunner",
    "sessionTitle",
    "webSearchProvider",
    "imageProvider",
    "environmentAgentsHome",
    "gitRoot",
}
LEGACY_PATCH_KEYS: Set[str] = COMMON_PATCH_KEYS | {"defaultEnvironment"}
TARGET_PATCH_KEYS: Set[str] = COMMON_PATCH_KEYS | {"defaultWorkspace"}

PATCH_WIRE_FIELD_ORDER: Tuple[str, ...] = (
    "newLineKey",
    "defaultWorkspace",
    "defaultRunner",
    "sessionTitle",
    "webSearchProvider",
    "imageProvider",
    "environmentAgentsHome",
    "gitRoot",
)

EXPECTED_COLUMNS: Dict[str, Dict[str, str]] = {
    "schema_version": {"singleton": "bool!", "version": "int4!"},
    "tenants": {
        "tenant_id": "text!",
        "name": "text!",
        "created_at": "timestamptz!",
        "updated_at": "timestamptz!",
        "deleting_at": "timestamptz",
    },
    "users": {
        "user_id": "text!",
        "tenant_id": "text!",
        "username": "text!",
        "email": "text",
        "email_verified_at": "timestamptz",
        "display_name": "text!",
        "password_hash": "text!",
        "password_updated_at": "timestamptz!",
        "tenant_role": "text!",
        "deleting_at": "timestamptz",
        "created_at": "timestamptz!",
    },
    "cloud_environments": {
        "owner_kind": "text!",
        "tenant_id": "text!",
        "user_id": "text",
        "environment_id": "text!",
        "display_name": "text!",
        "custom_display_name": "text",
        "os_platform": "text!",
        "hostname": "text!",
        "auto_detected_shells_json": "text!",
        "host_default_shell": "text",
        "revoked_at": "timestamptz",
        "last_heartbeat_at": "timestamptz",
        "created_at": "timestamptz!",
        "next_connection_generation": "int8!",
    },
    "tenant_shared_settings": {
        "tenant_id": "text!",
        "settings_json": "jsonb!",
        "context_dirs_json": "jsonb!",
        "revision": "int8!",
        "updated_at": "timestamptz!",
    },
    "user_shared_settings": {
        "user_id": "text!",
        "settings_json": "jsonb!",
        "rejected_tenant_context_dirs_json": "jsonb!",
        "custom_context_dirs_json": "jsonb!",
        "revision": "int8!",
        "updated_at": "timestamptz!",
    },
}


class ToolError(RuntimeError):
    def __init__(self, code: str, message: str, *, exit_code: int = 1, unknown_outcome: bool = False) -> None:
        super().__init__(message)
        self.code = code
        self.exit_code = exit_code
        self.unknown_outcome = unknown_outcome


def gate_error(code: str, message: str) -> ToolError:
    return ToolError(code, message, exit_code=2)


# ---------------------------------------------------------------------------
# Strict JSON parsing, Unicode validation & exact BusinessJson encoding
# ---------------------------------------------------------------------------

def _reject_constant(token: str) -> Any:
    raise ToolError("invalid_json_constant", f"Rejected non-standard JSON constant ({token}).", exit_code=1)


def _strict_object_pairs(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
    obj: Dict[str, Any] = {}
    for key, value in pairs:
        if key in obj:
            raise ToolError("duplicate_json_key", "Rejected JSON object with duplicate key.", exit_code=1)
        obj[key] = value
    return obj


def _validate_tree_scalars(value: Any, path: str = "$") -> None:
    if value is None or type(value) in (bool, int, float):
        return
    if isinstance(value, str):
        validate_unicode_scalar_string(value, path)
        return
    if isinstance(value, list):
        for idx, item in enumerate(value):
            _validate_tree_scalars(item, f"{path}[{idx}]")
        return
    if isinstance(value, dict):
        for key, item in value.items():
            validate_unicode_scalar_string(key, f"{path}.<key>")
            _validate_tree_scalars(item, f"{path}.<entry>")
        return
    raise ToolError("invalid_json_type", f"Unexpected value type at {path}.", exit_code=1)


def validate_unicode_scalar_string(text: str, field_desc: str) -> None:
    for idx, ch in enumerate(text):
        code = ord(ch)
        if 0xD800 <= code <= 0xDFFF:
            raise gate_error("invalid_unicode", f"Unpaired Unicode surrogate at {field_desc} (index {idx}).")


def strict_json_loads(raw: str, label: str) -> Any:
    if not isinstance(raw, str):
        raise ToolError("invalid_json_input", f"{label} is not a string.", exit_code=1)
    try:
        parsed = json.loads(
            raw,
            object_pairs_hook=_strict_object_pairs,
            parse_constant=_reject_constant,
        )
    except json.JSONDecodeError as exc:
        raise ToolError("invalid_json", f"Invalid JSON in {label} at line {exc.lineno} col {exc.colno}.", exit_code=1) from exc
    _validate_tree_scalars(parsed, label)
    return parsed


def load_json_file(path_str: str, label: str) -> Any:
    path = Path(path_str)
    try:
        raw_bytes = path.read_bytes()
    except OSError as exc:
        raise ToolError("io_error", f"Failed to read {label}: {exc.strerror or type(exc).__name__}.", exit_code=1) from exc
    try:
        text = raw_bytes.decode("utf-8", errors="strict")
    except UnicodeDecodeError as exc:
        raise ToolError("invalid_utf8", f"Invalid UTF-8 in {label} at byte {exc.start}.", exit_code=1) from exc
    return strict_json_loads(text, label)


def encode_business_json_string(text: str) -> str:
    """Matches BusinessJsonValidation.appendValidatedJsonString byte-for-byte."""
    out: List[str] = ['"']
    for ch in text:
        code = ord(ch)
        if 0xD800 <= code <= 0xDFFF:
            raise gate_error("invalid_unicode", "Unpaired Unicode surrogate encountered during wire encoding.")
        if ch == '"':
            out.append('\\"')
        elif ch == "\\":
            out.append("\\\\")
        elif ch == "\b":
            out.append("\\b")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        elif code < 0x20:
            # Note: \f (0x0c) encodes as \u000c (6 bytes) in BusinessJson, not \f (2 bytes).
            out.append(f"\\u00{code:02x}")
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


def render_business_json(value: Any) -> str:
    """Compact JSON matching BusinessJson.encode (no spaces, '/' unescaped, UTF-8 verbatim)."""
    if value is None:
        return "null"
    if type(value) is bool:
        return "true" if value else "false"
    if type(value) is int:
        return str(value)
    if type(value) is float:
        raise gate_error("unexpected_float", "Floating-point literal is unexpected in shared settings wire encoding.")
    if isinstance(value, str):
        return encode_business_json_string(value)
    if isinstance(value, list):
        return "[" + ",".join(render_business_json(item) for item in value) + "]"
    if isinstance(value, dict):
        parts: List[str] = []
        for key, item in value.items():
            if not isinstance(key, str):
                raise gate_error("invalid_object_key", "Object key must be a string.")
            parts.append(encode_business_json_string(key) + ":" + render_business_json(item))
        return "{" + ",".join(parts) + "}"
    raise gate_error("invalid_wire_type", "Unsupported value type for wire encoding.")


def canonical_json_bytes(value: Any) -> bytes:
    text = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return text.encode("utf-8", errors="strict")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def json_dumps_pg(value: Any) -> str:
    """Deterministic UTF-8 JSON for PostgreSQL JSONB writes (keys preserved, no ASCII escaping)."""
    return render_business_json(value)


def atomic_write_json(path_str: str, payload: Any, *, mode: int = 0o600, allow_overwrite: bool = True) -> None:
    target = Path(path_str)
    if not allow_overwrite and target.exists():
        raise ToolError("output_exists", "Output file already exists; pass --force to overwrite.", exit_code=1)
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}.", dir=str(target.parent))
    try:
        os.chmod(tmp_name, mode)
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as fh:
            json.dump(payload, fh, ensure_ascii=False, indent=2, sort_keys=False)
            fh.write("\n")
        if not allow_overwrite:
            try:
                os.link(tmp_name, target)
            except FileExistsError as exc:
                raise ToolError("output_exists", "Output file already exists; pass --force to overwrite.", exit_code=1) from exc
            os.unlink(tmp_name)
        else:
            os.replace(tmp_name, target)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def write_report(path_str: Optional[str], report: Dict[str, Any]) -> None:
    if path_str:
        atomic_write_json(path_str, report, mode=0o600, allow_overwrite=True)


# ---------------------------------------------------------------------------
# Strict domain validation (paths, AgentCwd, SharedSettingsPatch, budget)
# ---------------------------------------------------------------------------

def is_kotlin_blank(text: str) -> bool:
    return all(ch in KOTLIN_WHITESPACE for ch in text)


def is_ascii_letter(ch: str) -> bool:
    return ("A" <= ch <= "Z") or ("a" <= ch <= "z")


def validate_no_nul_or_surrogate(text: str, field_desc: str) -> None:
    validate_unicode_scalar_string(text, field_desc)
    if "\x00" in text:
        raise gate_error("nul_in_value", f"NUL character rejected at {field_desc}.")


def validate_non_blank_id(value: Any, field_desc: str) -> str:
    if not isinstance(value, str):
        raise gate_error("invalid_string_field", f"Expected string at {field_desc}.")
    validate_no_nul_or_surrogate(value, field_desc)
    if is_kotlin_blank(value):
        raise gate_error("blank_identifier", f"Blank identifier rejected at {field_desc}.")
    return value


def validate_workspace_path(value: Any, field_desc: str) -> str:
    """
    Validates a logical absolute workspace/context path without mutating it.
    Preserves whitespace (including trailing spaces), drive-letter case, and slash style.
    Accepts:
      - Explicit home root: '~', '~/...', '~\\...' (rejects '~user' / '~user/...')
      - POSIX absolute: '/...'
      - Windows drive root: '[A-Za-z]:/...' or '[A-Za-z]:\\...' (rejects bare 'C:' / 'C:rel')
      - Windows UNC root: '\\\\server\\share...' (rejects bare '\\\\' / '\\\\server')
    Rejects blank, NUL, unpaired surrogates, and bare relative paths (including '\\repo').
    """
    if not isinstance(value, str):
        raise gate_error("invalid_path_type", f"Expected string path at {field_desc}.")
    validate_no_nul_or_surrogate(value, field_desc)
    if is_kotlin_blank(value):
        raise gate_error("blank_path", f"Blank path rejected at {field_desc}.")
    if value == "~" or value.startswith("~/") or value.startswith("~\\"):
        return value
    if value.startswith("/"):
        return value
    if len(value) >= 3 and is_ascii_letter(value[0]) and value[1] == ":" and value[2] in ("/", "\\"):
        return value
    if UNC_PREFIX_RE.match(value):
        return value
    raise gate_error("relative_or_invalid_path", f"Bare relative or unsupported path rejected at {field_desc}.")


def validate_agent_cwd(value: Any, field_desc: str) -> Tuple[str, str]:
    if not isinstance(value, dict):
        raise gate_error("invalid_agent_cwd", f"Expected AgentCwd object at {field_desc}.")
    if set(value.keys()) != {"environmentId", "path"}:
        raise gate_error("invalid_agent_cwd_keys", f"AgentCwd must contain exactly environmentId and path at {field_desc}.")
    env_id = validate_non_blank_id(value["environmentId"], f"{field_desc}.environmentId")
    path = validate_workspace_path(value["path"], f"{field_desc}.path")
    return (env_id, path)


def cwd_to_dict(cwd: Tuple[str, str]) -> Dict[str, str]:
    return {"environmentId": cwd[0], "path": cwd[1]}


def require_strict_int(value: Any, field_desc: str, *, min_value: int = 0, max_value: int = LONG_MAX) -> int:
    if type(value) is not int:
        raise gate_error("invalid_integer", f"Expected integer at {field_desc}.")
    if not (min_value <= value <= max_value):
        raise gate_error("integer_out_of_range", f"Integer out of range at {field_desc}.")
    return value


def require_strict_bool(value: Any, field_desc: str) -> bool:
    if type(value) is not bool:
        raise gate_error("invalid_boolean", f"Expected boolean at {field_desc}.")
    return value


def require_exact_keys(obj: Dict[str, Any], allowed: Set[str], required: Set[str], field_desc: str) -> None:
    keys = set(obj.keys())
    unknown = keys - allowed
    if unknown:
        raise gate_error("unknown_key", f"Unexpected key(s) at {field_desc} (count={len(unknown)}).")
    missing = required - keys
    if missing:
        raise gate_error("missing_key", f"Missing required key(s) at {field_desc} (count={len(missing)}).")


def validate_setting_choice(
    raw: Any,
    field_desc: str,
    validate_value: Callable[[Any, str], Any],
) -> Dict[str, Any]:
    if not isinstance(raw, dict):
        raise gate_error("invalid_setting_choice", f"Expected SettingChoice object at {field_desc}.")
    tag = raw.get("type")
    if not isinstance(tag, str) or tag not in CHOICE_TYPES:
        raise gate_error("invalid_setting_choice_type", f"Invalid SettingChoice type at {field_desc}.")
    if tag in ("default", "unset"):
        require_exact_keys(raw, {"type"}, {"type"}, field_desc)
        return {"type": tag}
    require_exact_keys(raw, {"type", "value"}, {"type", "value"}, field_desc)
    return {"type": "set", "value": validate_value(raw["value"], f"{field_desc}.value")}


def _wire_choice(raw: Optional[Dict[str, Any]], wire_value: Callable[[Any], Any]) -> Dict[str, Any]:
    if raw is None:
        return {"type": "default"}
    tag = raw["type"]
    if tag in ("default", "unset"):
        return {"type": tag}
    return {"type": "set", "value": wire_value(raw["value"])}


def _validate_str_value(value: Any, field_desc: str) -> str:
    if not isinstance(value, str):
        raise gate_error("invalid_string_field", f"Expected string at {field_desc}.")
    validate_no_nul_or_surrogate(value, field_desc)
    return value


def _validate_known_effort(value: Any, field_desc: str) -> str:
    text = _validate_str_value(value, field_desc)
    if text not in KNOWN_EFFORTS:
        raise gate_error("invalid_reasoning_effort", f"Unknown known reasoning effort at {field_desc}.")
    return text


def _validate_legacy_tier(value: Any, field_desc: str) -> str:
    text = _validate_str_value(value, field_desc)
    if text not in LEGACY_TIERS:
        raise gate_error("invalid_legacy_service_tier", f"Unknown legacy service tier at {field_desc}.")
    return text


def _validate_llm_structured(obj: Dict[str, Any], tag: str, field_desc: str) -> Dict[str, Any]:
    if tag == "codex":
        require_exact_keys(
            obj,
            {"type", "providerId", "model", "effort", "tier"},
            {"type", "providerId", "model", "effort"},
            field_desc,
        )
        provider_id = validate_non_blank_id(obj["providerId"], f"{field_desc}.providerId")
        model = _validate_str_value(obj["model"], f"{field_desc}.model")
        effort = _validate_known_effort(obj["effort"], f"{field_desc}.effort")
        wire: Dict[str, Any] = {"type": "codex", "providerId": provider_id, "model": model, "effort": effort}
        if "tier" in obj and obj["tier"] is not None:
            tier = _validate_str_value(obj["tier"], f"{field_desc}.tier")
            if tier not in SPECIAL_TIERS:
                raise gate_error("invalid_service_tier", f"Invalid service tier at {field_desc}.tier.")
            wire["tier"] = tier
        return wire
    if tag == "deepseek":
        require_exact_keys(
            obj,
            {"type", "providerId", "model", "effort"},
            {"type", "providerId", "model", "effort"},
            field_desc,
        )
        return {
            "type": "deepseek",
            "providerId": validate_non_blank_id(obj["providerId"], f"{field_desc}.providerId"),
            "model": _validate_str_value(obj["model"], f"{field_desc}.model"),
            "effort": _validate_known_effort(obj["effort"], f"{field_desc}.effort"),
        }
    if tag == "gemini_interactions":
        require_exact_keys(
            obj,
            {"type", "providerId", "model", "thinkingLevel"},
            {"type", "providerId", "model"},
            field_desc,
        )
        wire = {
            "type": "gemini_interactions",
            "providerId": validate_non_blank_id(obj["providerId"], f"{field_desc}.providerId"),
            "model": _validate_str_value(obj["model"], f"{field_desc}.model"),
        }
        if "thinkingLevel" in obj and obj["thinkingLevel"] is not None:
            wire["thinkingLevel"] = _validate_known_effort(obj["thinkingLevel"], f"{field_desc}.thinkingLevel")
        return wire
    raise gate_error("invalid_llm_type", f"Unexpected structured LLM type at {field_desc}.")


def _validate_and_wire_runner(value: Any, field_desc: str) -> Dict[str, Any]:
    if not isinstance(value, dict):
        raise gate_error("invalid_default_runner", f"Expected object at {field_desc}.")
    tag = value.get("type")
    if not isinstance(tag, str):
        raise gate_error("missing_default_runner_type", f"Missing or invalid type at {field_desc}.")
    if tag == "responses":
        require_exact_keys(
            value,
            {"type", "providerId", "model", "reasoningEffort", "serviceTier"},
            {"type", "providerId", "model"},
            field_desc,
        )
        provider_id = validate_non_blank_id(value["providerId"], f"{field_desc}.providerId")
        model = _validate_str_value(value["model"], f"{field_desc}.model")
        effort_choice = (
            validate_setting_choice(value["reasoningEffort"], f"{field_desc}.reasoningEffort", _validate_str_value)
            if "reasoningEffort" in value
            else None
        )
        tier_choice = (
            validate_setting_choice(value["serviceTier"], f"{field_desc}.serviceTier", _validate_legacy_tier)
            if "serviceTier" in value
            else None
        )
        return {
            "type": "responses",
            "providerId": provider_id,
            "model": model,
            "reasoningEffort": _wire_choice(effort_choice, lambda v: v),
            "serviceTier": _wire_choice(tier_choice, lambda v: v),
        }
    if tag == "acp":
        has_opts = "opts" in value
        has_overrides = "overrides" in value
        if has_opts and has_overrides:
            raise gate_error("mixed_acp_overrides", f"Both opts and overrides present at {field_desc}.")
        allowed = {"type", "clientConfigId"} | ({"opts"} if has_opts else {"overrides"} if has_overrides else set())
        require_exact_keys(value, allowed, {"type", "clientConfigId"}, field_desc)
        client_id = validate_non_blank_id(value["clientConfigId"], f"{field_desc}.clientConfigId")
        raw_map = value.get("opts") if has_opts else value.get("overrides") if has_overrides else {}
        if not isinstance(raw_map, dict):
            raise gate_error("invalid_acp_overrides", f"Expected overrides object at {field_desc}.")
        overrides: Dict[str, str] = {}
        for k, v in raw_map.items():
            validate_no_nul_or_surrogate(k, f"{field_desc}.overrides.<key>")
            overrides[k] = _validate_str_value(v, f"{field_desc}.overrides.<value>")
        return {"type": "acp", "clientConfigId": client_id, "overrides": overrides}
    if tag in ("codex", "deepseek", "gemini_interactions"):
        return _validate_llm_structured(value, tag, field_desc)
    raise gate_error("invalid_default_runner_type", f"Invalid defaultRunner type at {field_desc}.")


def _validate_and_wire_title(value: Any, field_desc: str) -> Dict[str, Any]:
    if not isinstance(value, dict):
        raise gate_error("invalid_session_title", f"Expected object at {field_desc}.")
    if "type" not in value:
        require_exact_keys(
            value,
            {"providerId", "model", "reasoningEffort"},
            {"providerId", "model"},
            field_desc,
        )
        provider_id = validate_non_blank_id(value["providerId"], f"{field_desc}.providerId")
        model = _validate_str_value(value["model"], f"{field_desc}.model")
        effort_choice = (
            validate_setting_choice(value["reasoningEffort"], f"{field_desc}.reasoningEffort", _validate_str_value)
            if "reasoningEffort" in value
            else None
        )
        return {
            "providerId": provider_id,
            "model": model,
            "reasoningEffort": _wire_choice(effort_choice, lambda v: v),
        }
    tag = value["type"]
    if not isinstance(tag, str) or tag not in ("codex", "deepseek", "gemini_interactions"):
        raise gate_error("invalid_session_title_type", f"Invalid sessionTitle type at {field_desc}.")
    return _validate_llm_structured(value, tag, field_desc)


def validate_patch_to_wire(patch: Any, field_desc: str, *, mode: str) -> Dict[str, Any]:
    """
    Validates a SharedSettingsPatch object and returns its exact BusinessJson wire dict
    (with encodeDefaults=true and field order matching Kotlin declaration order).
    mode in {'legacy', 'target', 'either'}.
    """
    if not isinstance(patch, dict):
        raise gate_error("invalid_settings_json", f"settings_json must be a JSON object at {field_desc}.")
    has_old = "defaultEnvironment" in patch
    has_new = "defaultWorkspace" in patch
    if has_old and has_new:
        raise gate_error("mixed_default_workspace_keys", f"Both defaultEnvironment and defaultWorkspace present at {field_desc}.")
    if mode == "legacy":
        require_exact_keys(patch, LEGACY_PATCH_KEYS, set(), field_desc)
    elif mode == "target":
        require_exact_keys(patch, TARGET_PATCH_KEYS, set(), field_desc)
    else:
        require_exact_keys(patch, LEGACY_PATCH_KEYS | TARGET_PATCH_KEYS, set(), field_desc)

    def validate_newline(v: Any, fd: str) -> str:
        s = _validate_str_value(v, fd)
        if s not in KNOWN_NEW_LINE_KEYS:
            raise gate_error("invalid_newline_key", f"Invalid newLineKey at {fd}.")
        return s

    new_line = (
        validate_setting_choice(patch["newLineKey"], f"{field_desc}.newLineKey", validate_newline)
        if "newLineKey" in patch
        else None
    )
    if has_old:
        # Legacy value is validated strictly; wire projection uses placeholder only when called in target mode.
        default_ws = validate_setting_choice(
            patch["defaultEnvironment"], f"{field_desc}.defaultEnvironment", validate_non_blank_id
        )
    elif has_new:
        default_ws = validate_setting_choice(
            patch["defaultWorkspace"], f"{field_desc}.defaultWorkspace",
            lambda v, fd: cwd_to_dict(validate_agent_cwd(v, fd)),
        )
    else:
        default_ws = None

    default_runner = (
        validate_setting_choice(patch["defaultRunner"], f"{field_desc}.defaultRunner", _validate_and_wire_runner)
        if "defaultRunner" in patch
        else None
    )
    session_title = (
        validate_setting_choice(patch["sessionTitle"], f"{field_desc}.sessionTitle", _validate_and_wire_title)
        if "sessionTitle" in patch
        else None
    )
    web_search = (
        validate_setting_choice(patch["webSearchProvider"], f"{field_desc}.webSearchProvider", _validate_str_value)
        if "webSearchProvider" in patch
        else None
    )
    image_provider = (
        validate_setting_choice(patch["imageProvider"], f"{field_desc}.imageProvider", _validate_str_value)
        if "imageProvider" in patch
        else None
    )
    agents_home = (
        validate_setting_choice(patch["environmentAgentsHome"], f"{field_desc}.environmentAgentsHome", require_strict_bool)
        if "environmentAgentsHome" in patch
        else None
    )
    git_root = (
        validate_setting_choice(patch["gitRoot"], f"{field_desc}.gitRoot", require_strict_bool)
        if "gitRoot" in patch
        else None
    )

    wire_values: Dict[str, Dict[str, Any]] = {
        "newLineKey": _wire_choice(new_line, lambda v: v),
        "defaultWorkspace": _wire_choice(default_ws, lambda v: v),
        "defaultRunner": _wire_choice(default_runner, lambda v: v),
        "sessionTitle": _wire_choice(session_title, lambda v: v),
        "webSearchProvider": _wire_choice(web_search, lambda v: v),
        "imageProvider": _wire_choice(image_provider, lambda v: v),
        "environmentAgentsHome": _wire_choice(agents_home, lambda v: v),
        "gitRoot": _wire_choice(git_root, lambda v: v),
    }
    return {field_name: wire_values[field_name] for field_name in PATCH_WIRE_FIELD_ORDER}


def measure_tenant_layer_bytes(wire_patch: Dict[str, Any], dirs: List[Tuple[str, str]]) -> int:
    req = {
        # BusinessJson encodes Kotlin Long values as decimal strings.
        "expectedRevision": "0",
        "patch": wire_patch,
        "tenantContextDirs": [cwd_to_dict(c) for c in dirs],
    }
    return len(render_business_json(req).encode("utf-8"))


def measure_user_layer_bytes(
    wire_patch: Dict[str, Any],
    rejected: List[Tuple[str, str]],
    custom: List[Tuple[str, str]],
) -> int:
    req = {
        # BusinessJson encodes Kotlin Long values as decimal strings.
        "expectedRevision": "0",
        "patch": wire_patch,
        "rejectedTenantContextDirs": [cwd_to_dict(c) for c in rejected],
        "userCustomContextDirs": [cwd_to_dict(c) for c in custom],
    }
    return len(render_business_json(req).encode("utf-8"))


def classify_dir_list(raw: Any, field_desc: str) -> str:
    if not isinstance(raw, list):
        raise gate_error("invalid_dirs_json", f"Expected JSON array at {field_desc}.")
    has_str = False
    has_obj = False
    for idx, item in enumerate(raw):
        item_desc = f"{field_desc}[{idx}]"
        if isinstance(item, str):
            validate_no_nul_or_surrogate(item, item_desc)
            if is_kotlin_blank(item):
                raise gate_error("blank_legacy_dir", f"Blank legacy directory string at {item_desc}.")
            has_str = True
        elif isinstance(item, dict):
            validate_agent_cwd(item, item_desc)
            has_obj = True
        else:
            raise gate_error("invalid_dir_item", f"Directory item must be string or AgentCwd at {item_desc}.")
    if has_str and has_obj:
        return "mixed"
    if has_str:
        return "legacy"
    if has_obj:
        return "target"
    return "empty"


def classify_row_shape(patch: Dict[str, Any], dir_kinds: Sequence[str], field_desc: str) -> str:
    has_old = "defaultEnvironment" in patch
    has_new = "defaultWorkspace" in patch
    if has_old and has_new:
        return "mixed"
    has_legacy_dir = any(k == "legacy" for k in dir_kinds)
    has_target_dir = any(k == "target" for k in dir_kinds)
    if any(k == "mixed" for k in dir_kinds):
        return "mixed"
    if has_legacy_dir and has_target_dir:
        return "mixed"
    if has_old and has_target_dir:
        return "mixed"
    if has_new and has_legacy_dir:
        return "mixed"
    if has_old or has_legacy_dir:
        return "legacy"
    if has_new or has_target_dir:
        return "target"
    return "neutral"


def extract_default_env_info(patch: Dict[str, Any], field_desc: str) -> Optional[Dict[str, Any]]:
    if "defaultEnvironment" not in patch:
        return None
    return validate_setting_choice(patch["defaultEnvironment"], f"{field_desc}.defaultEnvironment", validate_non_blank_id)


def effective_context_dirs(
    tenant_dirs: Sequence[Tuple[str, str]],
    rejected_dirs: Sequence[Tuple[str, str]],
    custom_dirs: Sequence[Tuple[str, str]],
) -> List[Tuple[str, str]]:
    rejected_set = set(rejected_dirs)
    seen: Set[Tuple[str, str]] = set()
    result: List[Tuple[str, str]] = []
    for item in tenant_dirs:
        if item not in rejected_set and item not in seen:
            seen.add(item)
            result.append(item)
    for item in custom_dirs:
        if item not in seen:
            seen.add(item)
            result.append(item)
    return result


# ---------------------------------------------------------------------------
# Snapshot data model & deterministic hashing
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class EnvRecord:
    environment_id: str
    display_name: str
    owner_kind: str
    tenant_id: str
    user_id: Optional[str]
    revoked: bool

    def binding_tuple(self) -> Tuple[str, str, str, Optional[str], bool]:
        return (self.environment_id, self.owner_kind, self.tenant_id, self.user_id, self.revoked)

    def to_dict(self) -> Dict[str, Any]:
        return {
            "environmentId": self.environment_id,
            "displayName": self.display_name,
            "ownerKind": self.owner_kind,
            "tenantId": self.tenant_id,
            "userId": self.user_id,
            "revoked": self.revoked,
        }


@dataclass(frozen=True)
class TenantSettingsRow:
    tenant_id: str
    revision: int
    updated_at: str
    settings_json: Dict[str, Any]
    context_dirs_json: List[Any]

    def source_hash(self) -> str:
        return sha256_hex(canonical_json_bytes({
            "scope": "tenant",
            "tenantId": self.tenant_id,
            "revision": self.revision,
            "settingsJson": self.settings_json,
            "contextDirsJson": self.context_dirs_json,
        }))

    def to_snapshot_dict(self) -> Dict[str, Any]:
        return {
            "tenantId": self.tenant_id,
            "revision": self.revision,
            "updatedAt": self.updated_at,
            "settingsJson": self.settings_json,
            "contextDirsJson": self.context_dirs_json,
        }


@dataclass(frozen=True)
class UserSettingsRow:
    user_id: str
    tenant_id: str
    revision: int
    updated_at: str
    settings_json: Dict[str, Any]
    rejected_dirs_json: List[Any]
    custom_dirs_json: List[Any]

    def source_hash(self) -> str:
        return sha256_hex(canonical_json_bytes({
            "scope": "user",
            "userId": self.user_id,
            "tenantId": self.tenant_id,
            "revision": self.revision,
            "settingsJson": self.settings_json,
            "rejectedTenantContextDirsJson": self.rejected_dirs_json,
            "customContextDirsJson": self.custom_dirs_json,
        }))

    def to_snapshot_dict(self) -> Dict[str, Any]:
        return {
            "userId": self.user_id,
            "tenantId": self.tenant_id,
            "revision": self.revision,
            "updatedAt": self.updated_at,
            "settingsJson": self.settings_json,
            "rejectedTenantContextDirsJson": self.rejected_dirs_json,
            "customContextDirsJson": self.custom_dirs_json,
        }


@dataclass(frozen=True)
class SnapshotData:
    schema_version: int
    environments: Dict[str, EnvRecord]
    tenants: Dict[str, TenantSettingsRow]
    users: Dict[str, UserSettingsRow]

    def settings_digest(self) -> str:
        return sha256_hex(canonical_json_bytes({
            "schemaVersion": self.schema_version,
            "tenants": [
                {"tenantId": tid, "hash": self.tenants[tid].source_hash()}
                for tid in sorted(self.tenants.keys())
            ],
            "users": [
                {"userId": uid, "hash": self.users[uid].source_hash()}
                for uid in sorted(self.users.keys())
            ],
        }))

    def to_snapshot_dict(self) -> Dict[str, Any]:
        return {
            "format": SNAPSHOT_FORMAT,
            "schemaVersion": self.schema_version,
            "environments": [self.environments[k].to_dict() for k in sorted(self.environments.keys())],
            "tenants": [self.tenants[k].to_snapshot_dict() for k in sorted(self.tenants.keys())],
            "users": [self.users[k].to_snapshot_dict() for k in sorted(self.users.keys())],
        }


def parse_env_record(raw: Any, field_desc: str) -> EnvRecord:
    if not isinstance(raw, dict):
        raise gate_error("invalid_environment_record", f"Expected environment object at {field_desc}.")
    require_exact_keys(
        raw,
        {"environmentId", "displayName", "ownerKind", "tenantId", "userId", "revoked"},
        {"environmentId", "displayName", "ownerKind", "tenantId", "userId", "revoked"},
        field_desc,
    )
    env_id = validate_non_blank_id(raw["environmentId"], f"{field_desc}.environmentId")
    display_name = _validate_str_value(raw["displayName"], f"{field_desc}.displayName")
    owner_kind = _validate_str_value(raw["ownerKind"], f"{field_desc}.ownerKind")
    if owner_kind not in ("tenant", "user"):
        raise gate_error("invalid_environment_owner_kind", f"Invalid ownerKind at {field_desc}.")
    tenant_id = validate_non_blank_id(raw["tenantId"], f"{field_desc}.tenantId")
    raw_user = raw["userId"]
    if owner_kind == "user":
        user_id: Optional[str] = validate_non_blank_id(raw_user, f"{field_desc}.userId")
    else:
        if raw_user is not None:
            raise gate_error("invalid_environment_owner", f"Tenant environment must have null userId at {field_desc}.")
        user_id = None
    revoked = require_strict_bool(raw["revoked"], f"{field_desc}.revoked")
    return EnvRecord(env_id, display_name, owner_kind, tenant_id, user_id, revoked)


def load_snapshot_file(path_str: str) -> SnapshotData:
    raw = load_json_file(path_str, "snapshot")
    if not isinstance(raw, dict):
        raise gate_error("invalid_snapshot", "Snapshot root must be a JSON object.")
    require_exact_keys(
        raw,
        {"format", "schemaVersion", "environments", "tenants", "users"},
        {"format", "schemaVersion", "environments", "tenants", "users"},
        "snapshot",
    )
    if raw["format"] != SNAPSHOT_FORMAT:
        raise gate_error("invalid_snapshot_format", f"Expected snapshot format {SNAPSHOT_FORMAT}.")
    ver = require_strict_int(raw["schemaVersion"], "snapshot.schemaVersion", min_value=1, max_value=10000)
    if ver != SCHEMA_VERSION:
        raise gate_error("schema_version_mismatch", f"Expected schemaVersion {SCHEMA_VERSION}, got {ver}.")

    envs_raw = raw["environments"]
    if not isinstance(envs_raw, list):
        raise gate_error("invalid_snapshot_environments", "snapshot.environments must be an array.")
    envs: Dict[str, EnvRecord] = {}
    for idx, item in enumerate(envs_raw):
        rec = parse_env_record(item, f"snapshot.environments[{idx}]")
        if rec.environment_id in envs:
            raise gate_error("duplicate_environment_id", f"Duplicate environmentId at snapshot.environments[{idx}].")
        envs[rec.environment_id] = rec

    tenants_raw = raw["tenants"]
    if not isinstance(tenants_raw, list):
        raise gate_error("invalid_snapshot_tenants", "snapshot.tenants must be an array.")
    tenants: Dict[str, TenantSettingsRow] = {}
    for idx, item in enumerate(tenants_raw):
        fd = f"snapshot.tenants[{idx}]"
        if not isinstance(item, dict):
            raise gate_error("invalid_tenant_row", f"Expected object at {fd}.")
        require_exact_keys(
            item,
            {"tenantId", "revision", "updatedAt", "settingsJson", "contextDirsJson"},
            {"tenantId", "revision", "updatedAt", "settingsJson", "contextDirsJson"},
            fd,
        )
        tid = validate_non_blank_id(item["tenantId"], f"{fd}.tenantId")
        if tid in tenants:
            raise gate_error("duplicate_tenant_row", f"Duplicate tenant row at {fd}.")
        rev = require_strict_int(item["revision"], f"{fd}.revision", min_value=1, max_value=LONG_MAX)
        updated_at = _validate_str_value(item["updatedAt"], f"{fd}.updatedAt")
        settings_json = item["settingsJson"]
        dirs_json = item["contextDirsJson"]
        if not isinstance(settings_json, dict) or not isinstance(dirs_json, list):
            raise gate_error("invalid_tenant_json_types", f"settingsJson must be object and contextDirsJson array at {fd}.")
        tenants[tid] = TenantSettingsRow(tid, rev, updated_at, settings_json, dirs_json)

    users_raw = raw["users"]
    if not isinstance(users_raw, list):
        raise gate_error("invalid_snapshot_users", "snapshot.users must be an array.")
    users: Dict[str, UserSettingsRow] = {}
    for idx, item in enumerate(users_raw):
        fd = f"snapshot.users[{idx}]"
        if not isinstance(item, dict):
            raise gate_error("invalid_user_row", f"Expected object at {fd}.")
        require_exact_keys(
            item,
            {
                "userId", "tenantId", "revision", "updatedAt",
                "settingsJson", "rejectedTenantContextDirsJson", "customContextDirsJson",
            },
            {
                "userId", "tenantId", "revision", "updatedAt",
                "settingsJson", "rejectedTenantContextDirsJson", "customContextDirsJson",
            },
            fd,
        )
        uid = validate_non_blank_id(item["userId"], f"{fd}.userId")
        if uid in users:
            raise gate_error("duplicate_user_row", f"Duplicate user row at {fd}.")
        tid = validate_non_blank_id(item["tenantId"], f"{fd}.tenantId")
        rev = require_strict_int(item["revision"], f"{fd}.revision", min_value=1, max_value=LONG_MAX)
        updated_at = _validate_str_value(item["updatedAt"], f"{fd}.updatedAt")
        settings_json = item["settingsJson"]
        rejected_json = item["rejectedTenantContextDirsJson"]
        custom_json = item["customContextDirsJson"]
        if not isinstance(settings_json, dict) or not isinstance(rejected_json, list) or not isinstance(custom_json, list):
            raise gate_error("invalid_user_json_types", f"Invalid JSON column types at {fd}.")
        users[uid] = UserSettingsRow(uid, tid, rev, updated_at, settings_json, rejected_json, custom_json)

    return SnapshotData(ver, envs, tenants, users)


# ---------------------------------------------------------------------------
# Mapping export, strict validation, transformation & verification
# ---------------------------------------------------------------------------

def _assert_unique_legacy_list(raw: List[Any], field_desc: str) -> List[str]:
    seen: Set[str] = set()
    out: List[str] = []
    for idx, item in enumerate(raw):
        if not isinstance(item, str):
            raise gate_error("non_legacy_dir_item", f"Expected legacy string entry at {field_desc}[{idx}].")
        validate_no_nul_or_surrogate(item, f"{field_desc}[{idx}]")
        if is_kotlin_blank(item):
            raise gate_error("blank_legacy_dir", f"Blank legacy directory string at {field_desc}[{idx}].")
        if item in seen:
            raise gate_error("duplicate_legacy_dir_in_source", f"Duplicate legacy directory string at {field_desc}[{idx}].")
        seen.add(item)
        out.append(item)
    return out


def _inspect_snapshot_shapes(snapshot: SnapshotData) -> Tuple[Dict[str, str], Dict[str, str]]:
    tenant_shapes: Dict[str, str] = {}
    user_shapes: Dict[str, str] = {}
    for tid in sorted(snapshot.tenants.keys()):
        row = snapshot.tenants[tid]
        fd = f"tenant[{tid}]"
        dir_kind = classify_dir_list(row.context_dirs_json, f"{fd}.contextDirsJson")
        shape = classify_row_shape(row.settings_json, [dir_kind], fd)
        if shape == "mixed":
            raise gate_error("mixed_shape_row", f"Mixed legacy/target shape detected at {fd}.")
        validate_patch_to_wire(row.settings_json, f"{fd}.settingsJson", mode="target" if shape == "target" else "legacy")
        tenant_shapes[tid] = shape

    for uid in sorted(snapshot.users.keys()):
        row = snapshot.users[uid]
        fd = f"user[{uid}]"
        rej_kind = classify_dir_list(row.rejected_dirs_json, f"{fd}.rejectedTenantContextDirsJson")
        cus_kind = classify_dir_list(row.custom_dirs_json, f"{fd}.customContextDirsJson")
        shape = classify_row_shape(row.settings_json, [rej_kind, cus_kind], fd)
        if shape == "mixed":
            raise gate_error("mixed_shape_row", f"Mixed legacy/target shape detected at {fd}.")
        validate_patch_to_wire(row.settings_json, f"{fd}.settingsJson", mode="target" if shape == "target" else "legacy")
        user_shapes[uid] = shape

    has_legacy = any(s == "legacy" for s in tenant_shapes.values()) or any(s == "legacy" for s in user_shapes.values())
    has_target = any(s == "target" for s in tenant_shapes.values()) or any(s == "target" for s in user_shapes.values())
    if has_legacy and has_target:
        raise gate_error("partial_migration_detected", "Snapshot mixes legacy and already-migrated target rows.")
    if has_target and not has_legacy:
        raise gate_error("already_migrated", "Snapshot contains target-shape rows and no legacy rows; run verify instead.")
    return tenant_shapes, user_shapes


def build_mapping_template(snapshot: SnapshotData) -> Dict[str, Any]:
    _inspect_snapshot_shapes(snapshot)
    tenant_legacy_sets: Dict[str, Set[str]] = {}
    tenants_out: List[Dict[str, Any]] = []
    for tid in sorted(snapshot.tenants.keys()):
        row = snapshot.tenants[tid]
        fd = f"tenant[{tid}]"
        dirs = _assert_unique_legacy_list(row.context_dirs_json, f"{fd}.contextDirsJson")
        tenant_legacy_sets[tid] = set(dirs)
        default_env = extract_default_env_info(row.settings_json, f"{fd}.settingsJson")
        default_ws_mapping: Optional[Dict[str, Any]] = None
        if default_env is not None and default_env["type"] == "set":
            default_ws_mapping = {
                "legacyEnvironmentId": default_env["value"],
                "target": None,
                "allowEnvironmentChange": False,
            }
        tenants_out.append({
            "tenantId": tid,
            "revision": row.revision,
            "sourceRowSha256": row.source_hash(),
            "defaultEnvironment": default_env,
            "defaultWorkspaceMapping": default_ws_mapping,
            "contextDirs": [{"legacyPath": p, "target": None} for p in dirs],
        })

    users_out: List[Dict[str, Any]] = []
    for uid in sorted(snapshot.users.keys()):
        row = snapshot.users[uid]
        fd = f"user[{uid}]"
        rejected = _assert_unique_legacy_list(row.rejected_dirs_json, f"{fd}.rejectedTenantContextDirsJson")
        custom = _assert_unique_legacy_list(row.custom_dirs_json, f"{fd}.customContextDirsJson")
        tenant_set = tenant_legacy_sets.get(row.tenant_id, set())
        inherited = [{"legacyPath": p} for p in rejected if p in tenant_set]
        orphans = [
            {"legacyPath": p, "target": None, "allowDanglingEnvironment": False}
            for p in rejected
            if p not in tenant_set
        ]
        default_env = extract_default_env_info(row.settings_json, f"{fd}.settingsJson")
        default_ws_mapping = None
        if default_env is not None and default_env["type"] == "set":
            default_ws_mapping = {
                "legacyEnvironmentId": default_env["value"],
                "target": None,
                "allowEnvironmentChange": False,
            }
        users_out.append({
            "userId": uid,
            "tenantId": row.tenant_id,
            "revision": row.revision,
            "sourceRowSha256": row.source_hash(),
            "defaultEnvironment": default_env,
            "defaultWorkspaceMapping": default_ws_mapping,
            "inheritedTenantContextDirs": inherited,
            "orphanRejectedTenantContextDirs": orphans,
            "userCustomContextDirs": [{"legacyPath": p, "target": None} for p in custom],
        })

    return {
        "format": MAPPING_FORMAT,
        "schemaVersion": SCHEMA_VERSION,
        "sourceSnapshotSha256": snapshot.settings_digest(),
        "environments": [snapshot.environments[k].to_dict() for k in sorted(snapshot.environments.keys())],
        "tenants": tenants_out,
        "users": users_out,
    }


def _check_env_access_for_tenant(envs: Dict[str, EnvRecord], env_id: str, tenant_id: str, fd: str) -> None:
    env = envs.get(env_id)
    if env is None:
        raise gate_error("unknown_environment", f"Referenced environment does not exist at {fd}.")
    if env.revoked:
        raise gate_error("revoked_environment", f"Referenced environment is revoked at {fd}.")
    if env.tenant_id != tenant_id:
        raise gate_error("cross_tenant_environment", f"Environment belongs to another tenant at {fd}.")
    if env.owner_kind != "tenant" or env.user_id is not None:
        raise gate_error("tenant_references_private_environment", f"Tenant cannot reference a personal environment at {fd}.")


def _check_env_access_for_user(envs: Dict[str, EnvRecord], env_id: str, tenant_id: str, user_id: str, fd: str) -> None:
    env = envs.get(env_id)
    if env is None:
        raise gate_error("unknown_environment", f"Referenced environment does not exist at {fd}.")
    if env.revoked:
        raise gate_error("revoked_environment", f"Referenced environment is revoked at {fd}.")
    if env.tenant_id != tenant_id:
        raise gate_error("cross_tenant_environment", f"Environment belongs to another tenant at {fd}.")
    if env.owner_kind == "user" and env.user_id != user_id:
        raise gate_error("foreign_private_environment", f"User cannot reference another user's private environment at {fd}.")


def _check_env_access_for_orphan_rejection(
    envs: Dict[str, EnvRecord],
    env_id: str,
    tenant_id: str,
    allow_dangling: bool,
    fd: str,
) -> bool:
    """Returns True if the preserved orphan rejection points to a revoked or missing environment."""
    env = envs.get(env_id)
    if env is None:
        if not allow_dangling:
            raise gate_error(
                "dangling_rejection_environment_requires_confirmation",
                f"Orphan rejection targets a missing environment without allowDanglingEnvironment=true at {fd}.",
            )
        return True
    if env.tenant_id != tenant_id:
        raise gate_error("cross_tenant_environment", f"Orphan rejection cannot target another tenant's environment at {fd}.")
    if env.owner_kind != "tenant" or env.user_id is not None:
        raise gate_error("orphan_rejection_references_private_environment", f"Orphan rejection cannot target a personal environment at {fd}.")
    if env.revoked:
        if not allow_dangling:
            raise gate_error(
                "dangling_rejection_environment_requires_confirmation",
                f"Orphan rejection targets a revoked environment without allowDanglingEnvironment=true at {fd}.",
            )
        return True
    return False


def _parse_dir_mapping_list(
    raw: Any,
    field_desc: str,
    *,
    allow_dangling_flag: bool = False,
) -> List[Tuple[str, Tuple[str, str], bool]]:
    if not isinstance(raw, list):
        raise gate_error("invalid_mapping_list", f"Expected array at {field_desc}.")
    seen_legacy: Set[str] = set()
    out: List[Tuple[str, Tuple[str, str], bool]] = []
    allowed = {"legacyPath", "target"} | ({"allowDanglingEnvironment"} if allow_dangling_flag else set())
    required = {"legacyPath", "target"}
    for idx, item in enumerate(raw):
        fd = f"{field_desc}[{idx}]"
        if not isinstance(item, dict):
            raise gate_error("invalid_mapping_entry", f"Expected object at {fd}.")
        require_exact_keys(item, allowed, required, fd)
        legacy_path = _validate_str_value(item["legacyPath"], f"{fd}.legacyPath")
        if is_kotlin_blank(legacy_path):
            raise gate_error("blank_legacy_path", f"Blank legacyPath at {fd}.")
        if legacy_path in seen_legacy:
            raise gate_error("duplicate_mapping_entry", f"Duplicate legacyPath in mapping at {fd}.")
        seen_legacy.add(legacy_path)
        if item["target"] is None:
            raise gate_error("missing_mapping", f"Unfilled mapping target (null) at {fd}.")
        target = validate_agent_cwd(item["target"], f"{fd}.target")
        allow_dangling = (
            require_strict_bool(item["allowDanglingEnvironment"], f"{fd}.allowDanglingEnvironment")
            if allow_dangling_flag and "allowDanglingEnvironment" in item
            else False
        )
        out.append((legacy_path, target, allow_dangling))
    return out


def _parse_default_ws_mapping(
    raw: Any,
    default_env: Optional[Dict[str, Any]],
    field_desc: str,
) -> Optional[Tuple[str, Tuple[str, str], bool]]:
    if default_env is None or default_env["type"] != "set":
        if raw is not None:
            raise gate_error("unexpected_default_workspace_mapping", f"defaultWorkspaceMapping must be null when defaultEnvironment is not set at {field_desc}.")
        return None
    if not isinstance(raw, dict):
        raise gate_error("missing_mapping", f"Missing defaultWorkspaceMapping object at {field_desc}.")
    require_exact_keys(
        raw,
        {"legacyEnvironmentId", "target", "allowEnvironmentChange"},
        {"legacyEnvironmentId", "target"},
        field_desc,
    )
    legacy_env_id = validate_non_blank_id(raw["legacyEnvironmentId"], f"{field_desc}.legacyEnvironmentId")
    if legacy_env_id != default_env["value"]:
        raise gate_error("default_env_mismatch", f"defaultWorkspaceMapping.legacyEnvironmentId differs from source at {field_desc}.")
    if raw["target"] is None:
        raise gate_error("missing_mapping", f"Unfilled defaultWorkspaceMapping.target (null) at {field_desc}.")
    target = validate_agent_cwd(raw["target"], f"{field_desc}.target")
    allow_change = (
        require_strict_bool(raw["allowEnvironmentChange"], f"{field_desc}.allowEnvironmentChange")
        if "allowEnvironmentChange" in raw
        else False
    )
    if target[0] != legacy_env_id and not allow_change:
        raise gate_error(
            "default_env_change_requires_confirmation",
            f"Target environmentId differs from legacy defaultEnvironment without allowEnvironmentChange=true at {field_desc}.",
        )
    return (legacy_env_id, target, allow_change)


def _rewrite_patch_default_workspace(
    source_patch: Dict[str, Any],
    default_env: Optional[Dict[str, Any]],
    default_ws_target: Optional[Tuple[str, str]],
) -> Dict[str, Any]:
    if default_env is None:
        return dict(source_patch)
    out: Dict[str, Any] = {}
    for key, val in source_patch.items():
        if key == "defaultEnvironment":
            if default_env["type"] == "default":
                out["defaultWorkspace"] = {"type": "default"}
            elif default_env["type"] == "unset":
                out["defaultWorkspace"] = {"type": "unset"}
            else:
                assert default_ws_target is not None
                out["defaultWorkspace"] = {"type": "set", "value": cwd_to_dict(default_ws_target)}
        else:
            out[key] = val
    return out


def _assert_unrelated_patch_unchanged(before: Dict[str, Any], after: Dict[str, Any], field_desc: str) -> None:
    b_rest = {k: v for k, v in before.items() if k not in ("defaultEnvironment", "defaultWorkspace")}
    a_rest = {k: v for k, v in after.items() if k not in ("defaultEnvironment", "defaultWorkspace")}
    if canonical_json_bytes(b_rest) != canonical_json_bytes(a_rest):
        raise gate_error("unrelated_patch_mutated", f"Unrelated settings_json fields changed at {field_desc}.")


@dataclass(frozen=True)
class PlannedTenantUpdate:
    tenant_id: str
    expected_revision: int
    new_revision: int
    changed: bool
    old_settings_json: Dict[str, Any]
    old_context_dirs_json: List[Any]
    new_settings_json: Dict[str, Any]
    new_context_dirs: List[Tuple[str, str]]
    wire_bytes: int


@dataclass(frozen=True)
class PlannedUserUpdate:
    user_id: str
    tenant_id: str
    expected_revision: int
    new_revision: int
    changed: bool
    old_settings_json: Dict[str, Any]
    old_rejected_dirs_json: List[Any]
    old_custom_dirs_json: List[Any]
    new_settings_json: Dict[str, Any]
    new_rejected_dirs: List[Tuple[str, str]]
    new_custom_dirs: List[Tuple[str, str]]
    wire_bytes: int
    reused_tenant_rejections: int
    orphan_rejections: int
    dangling_env_rejections: int
    effective_count: int
    effective_sha256: str


@dataclass(frozen=True)
class MigrationPlan:
    source_snapshot_sha256: str
    tenant_updates: List[PlannedTenantUpdate]
    user_updates: List[PlannedUserUpdate]
    target_snapshot: SnapshotData

    def summary(self) -> Dict[str, Any]:
        return {
            "source_snapshot_sha256": self.source_snapshot_sha256,
            "tenant_rows": len(self.tenant_updates),
            "tenant_rows_changed": sum(1 for u in self.tenant_updates if u.changed),
            "tenant_max_bytes": max((u.wire_bytes for u in self.tenant_updates), default=0),
            "user_rows": len(self.user_updates),
            "user_rows_changed": sum(1 for u in self.user_updates if u.changed),
            "user_max_bytes": max((u.wire_bytes for u in self.user_updates), default=0),
            "reused_tenant_rejections": sum(u.reused_tenant_rejections for u in self.user_updates),
            "orphan_rejections": sum(u.orphan_rejections for u in self.user_updates),
            "dangling_env_rejections": sum(u.dangling_env_rejections for u in self.user_updates),
            "layer_max_budget_bytes": SHARED_SETTINGS_LAYER_MAX_BYTES,
            "users_effective": [
                {
                    "user_id": u.user_id,
                    "revision_before": u.expected_revision,
                    "revision_after": u.new_revision,
                    "changed": u.changed,
                    "bytes": u.wire_bytes,
                    "effective_count": u.effective_count,
                    "effective_sha256": u.effective_sha256,
                    "orphan_rejections": u.orphan_rejections,
                    "dangling_env_rejections": u.dangling_env_rejections,
                }
                for u in self.user_updates
            ],
            "tenants_summary": [
                {
                    "tenant_id": t.tenant_id,
                    "revision_before": t.expected_revision,
                    "revision_after": t.new_revision,
                    "changed": t.changed,
                    "bytes": t.wire_bytes,
                    "dir_count": len(t.new_context_dirs),
                }
                for t in self.tenant_updates
            ],
        }


def build_and_validate_plan(snapshot: SnapshotData, mapping: Any) -> MigrationPlan:
    _inspect_snapshot_shapes(snapshot)
    if not isinstance(mapping, dict):
        raise gate_error("invalid_mapping", "Mapping root must be a JSON object.")
    require_exact_keys(
        mapping,
        {"format", "schemaVersion", "sourceSnapshotSha256", "environments", "tenants", "users"},
        {"format", "schemaVersion", "sourceSnapshotSha256", "environments", "tenants", "users"},
        "mapping",
    )
    if mapping["format"] != MAPPING_FORMAT:
        raise gate_error("invalid_mapping_format", f"Expected mapping format {MAPPING_FORMAT}.")
    ver = require_strict_int(mapping["schemaVersion"], "mapping.schemaVersion", min_value=1, max_value=10000)
    if ver != SCHEMA_VERSION:
        raise gate_error("schema_version_mismatch", f"Expected mapping schemaVersion {SCHEMA_VERSION}, got {ver}.")

    live_digest = snapshot.settings_digest()
    if mapping["sourceSnapshotSha256"] != live_digest:
        raise gate_error("snapshot_drift", "Mapping sourceSnapshotSha256 does not match current settings snapshot.")

    map_envs_raw = mapping["environments"]
    if not isinstance(map_envs_raw, list):
        raise gate_error("invalid_mapping_environments", "mapping.environments must be an array.")
    map_envs: Dict[str, EnvRecord] = {}
    for idx, item in enumerate(map_envs_raw):
        rec = parse_env_record(item, f"mapping.environments[{idx}]")
        if rec.environment_id in map_envs:
            raise gate_error("duplicate_environment_id", f"Duplicate environmentId in mapping.environments[{idx}].")
        map_envs[rec.environment_id] = rec

    map_tenants_raw = mapping["tenants"]
    map_users_raw = mapping["users"]
    if not isinstance(map_tenants_raw, list) or not isinstance(map_users_raw, list):
        raise gate_error("invalid_mapping_sections", "mapping.tenants and mapping.users must be arrays.")

    map_tenants: Dict[str, Dict[str, Any]] = {}
    for idx, item in enumerate(map_tenants_raw):
        fd = f"mapping.tenants[{idx}]"
        if not isinstance(item, dict):
            raise gate_error("invalid_tenant_mapping", f"Expected object at {fd}.")
        require_exact_keys(
            item,
            {"tenantId", "revision", "sourceRowSha256", "defaultEnvironment", "defaultWorkspaceMapping", "contextDirs"},
            {"tenantId", "revision", "sourceRowSha256", "defaultEnvironment", "defaultWorkspaceMapping", "contextDirs"},
            fd,
        )
        tid = validate_non_blank_id(item["tenantId"], f"{fd}.tenantId")
        if tid in map_tenants:
            raise gate_error("duplicate_tenant_mapping", f"Duplicate tenant mapping entry at {fd}.")
        map_tenants[tid] = item

    map_users: Dict[str, Dict[str, Any]] = {}
    for idx, item in enumerate(map_users_raw):
        fd = f"mapping.users[{idx}]"
        if not isinstance(item, dict):
            raise gate_error("invalid_user_mapping", f"Expected object at {fd}.")
        require_exact_keys(
            item,
            {
                "userId", "tenantId", "revision", "sourceRowSha256",
                "defaultEnvironment", "defaultWorkspaceMapping",
                "inheritedTenantContextDirs", "orphanRejectedTenantContextDirs", "userCustomContextDirs",
            },
            {
                "userId", "tenantId", "revision", "sourceRowSha256",
                "defaultEnvironment", "defaultWorkspaceMapping",
                "inheritedTenantContextDirs", "orphanRejectedTenantContextDirs", "userCustomContextDirs",
            },
            fd,
        )
        uid = validate_non_blank_id(item["userId"], f"{fd}.userId")
        if uid in map_users:
            raise gate_error("duplicate_user_mapping", f"Duplicate user mapping entry at {fd}.")
        map_users[uid] = item

    if set(map_tenants.keys()) != set(snapshot.tenants.keys()):
        raise gate_error("tenant_set_drift", "Mapping tenant set does not match current snapshot.")
    if set(map_users.keys()) != set(snapshot.users.keys()):
        raise gate_error("user_set_drift", "Mapping user set does not match current snapshot.")

    def verify_referenced_env_unchanged(env_id: str, fd: str) -> None:
        exported = map_envs.get(env_id)
        current = snapshot.environments.get(env_id)
        if exported is not None and current is None:
            raise gate_error("environment_drift", f"Referenced environment disappeared since export at {fd}.")
        if exported is None and current is not None:
            raise gate_error("environment_drift", f"Referenced environment appeared since export at {fd}.")
        if exported is not None and current is not None and exported.binding_tuple() != current.binding_tuple():
            raise gate_error("environment_drift", f"Referenced environment ownership or revocation changed since export at {fd}.")

    tenant_dir_maps: Dict[str, Dict[str, Tuple[str, str]]] = {}
    tenant_mapped_lists: Dict[str, List[Tuple[str, str]]] = {}
    tenant_updates: List[PlannedTenantUpdate] = []
    target_tenants: Dict[str, TenantSettingsRow] = {}

    for tid in sorted(snapshot.tenants.keys()):
        row = snapshot.tenants[tid]
        m = map_tenants[tid]
        fd = f"tenant[{tid}]"
        exp_rev = require_strict_int(m["revision"], f"{fd}.revision", min_value=1, max_value=LONG_MAX)
        if exp_rev != row.revision:
            raise gate_error("revision_drift", f"Tenant revision mismatch at {fd}.")
        if m["sourceRowSha256"] != row.source_hash():
            raise gate_error("row_hash_drift", f"Tenant sourceRowSha256 mismatch at {fd}.")

        source_dirs = _assert_unique_legacy_list(row.context_dirs_json, f"{fd}.contextDirsJson")
        default_env = extract_default_env_info(row.settings_json, f"{fd}.settingsJson")
        if canonical_json_bytes(m["defaultEnvironment"]) != canonical_json_bytes(default_env):
            raise gate_error("default_env_drift", f"Tenant defaultEnvironment snapshot mismatch at {fd}.")

        default_ws_parsed = _parse_default_ws_mapping(m["defaultWorkspaceMapping"], default_env, f"{fd}.defaultWorkspaceMapping")
        default_ws_target: Optional[Tuple[str, str]] = None
        if default_ws_parsed is not None:
            _, default_ws_target, _ = default_ws_parsed
            verify_referenced_env_unchanged(default_ws_target[0], f"{fd}.defaultWorkspaceMapping.target")
            _check_env_access_for_tenant(snapshot.environments, default_ws_target[0], tid, f"{fd}.defaultWorkspaceMapping.target")

        dir_entries = _parse_dir_mapping_list(m["contextDirs"], f"{fd}.contextDirs")
        if [e[0] for e in dir_entries] != source_dirs:
            raise gate_error("mapping_order_or_set_mismatch", f"Tenant contextDirs mapping keys/order do not match source at {fd}.")

        dir_map: Dict[str, Tuple[str, str]] = {}
        mapped_targets_seen: Set[Tuple[str, str]] = set()
        mapped_dirs: List[Tuple[str, str]] = []
        for idx, (legacy_path, target, _) in enumerate(dir_entries):
            efd = f"{fd}.contextDirs[{idx}]"
            verify_referenced_env_unchanged(target[0], efd)
            _check_env_access_for_tenant(snapshot.environments, target[0], tid, efd)
            if target in mapped_targets_seen:
                raise gate_error("mapping_collision", f"Two legacy paths collided onto the same AgentCwd at {efd}.")
            mapped_targets_seen.add(target)
            dir_map[legacy_path] = target
            mapped_dirs.append(target)

        tenant_dir_maps[tid] = dir_map
        tenant_mapped_lists[tid] = mapped_dirs

        new_patch = _rewrite_patch_default_workspace(row.settings_json, default_env, default_ws_target)
        _assert_unrelated_patch_unchanged(row.settings_json, new_patch, fd)
        wire_patch = validate_patch_to_wire(new_patch, f"{fd}.newSettingsJson", mode="target")
        wire_bytes = measure_tenant_layer_bytes(wire_patch, mapped_dirs)
        if wire_bytes > SHARED_SETTINGS_LAYER_MAX_BYTES:
            raise gate_error("budget_exceeded", f"Tenant layer exceeds {SHARED_SETTINGS_LAYER_MAX_BYTES} bytes at {fd} ({wire_bytes}).")

        new_dirs_json: List[Any] = [cwd_to_dict(c) for c in mapped_dirs]
        changed = (
            canonical_json_bytes(row.settings_json) != canonical_json_bytes(new_patch)
            or canonical_json_bytes(row.context_dirs_json) != canonical_json_bytes(new_dirs_json)
        )
        if changed and row.revision >= LONG_MAX:
            raise gate_error("revision_overflow", f"Tenant revision reached LONG_MAX at {fd}.")
        new_rev = row.revision + 1 if changed else row.revision

        tenant_updates.append(PlannedTenantUpdate(
            tenant_id=tid,
            expected_revision=row.revision,
            new_revision=new_rev,
            changed=changed,
            old_settings_json=row.settings_json,
            old_context_dirs_json=row.context_dirs_json,
            new_settings_json=new_patch,
            new_context_dirs=mapped_dirs,
            wire_bytes=wire_bytes,
        ))
        target_tenants[tid] = TenantSettingsRow(tid, new_rev, row.updated_at, new_patch, new_dirs_json)

    user_updates: List[PlannedUserUpdate] = []
    target_users: Dict[str, UserSettingsRow] = {}

    for uid in sorted(snapshot.users.keys()):
        row = snapshot.users[uid]
        m = map_users[uid]
        fd = f"user[{uid}]"
        if m["tenantId"] != row.tenant_id:
            raise gate_error("tenant_binding_drift", f"User tenantId mismatch at {fd}.")
        exp_rev = require_strict_int(m["revision"], f"{fd}.revision", min_value=1, max_value=LONG_MAX)
        if exp_rev != row.revision:
            raise gate_error("revision_drift", f"User revision mismatch at {fd}.")
        if m["sourceRowSha256"] != row.source_hash():
            raise gate_error("row_hash_drift", f"User sourceRowSha256 mismatch at {fd}.")

        source_rejected = _assert_unique_legacy_list(row.rejected_dirs_json, f"{fd}.rejectedTenantContextDirsJson")
        source_custom = _assert_unique_legacy_list(row.custom_dirs_json, f"{fd}.customContextDirsJson")
        default_env = extract_default_env_info(row.settings_json, f"{fd}.settingsJson")
        if canonical_json_bytes(m["defaultEnvironment"]) != canonical_json_bytes(default_env):
            raise gate_error("default_env_drift", f"User defaultEnvironment snapshot mismatch at {fd}.")

        default_ws_parsed = _parse_default_ws_mapping(m["defaultWorkspaceMapping"], default_env, f"{fd}.defaultWorkspaceMapping")
        default_ws_target = None
        if default_ws_parsed is not None:
            _, default_ws_target, _ = default_ws_parsed
            verify_referenced_env_unchanged(default_ws_target[0], f"{fd}.defaultWorkspaceMapping.target")
            _check_env_access_for_user(snapshot.environments, default_ws_target[0], row.tenant_id, uid, f"{fd}.defaultWorkspaceMapping.target")

        tenant_dir_map = tenant_dir_maps.get(row.tenant_id, {})
        tenant_target_set = set(tenant_mapped_lists.get(row.tenant_id, []))
        expected_inherited = [p for p in source_rejected if p in tenant_dir_map]
        expected_orphans = [p for p in source_rejected if p not in tenant_dir_map]

        inherited_raw = m["inheritedTenantContextDirs"]
        if not isinstance(inherited_raw, list):
            raise gate_error("invalid_inherited_list", f"inheritedTenantContextDirs must be an array at {fd}.")
        inherited_paths: List[str] = []
        for idx, item in enumerate(inherited_raw):
            ifd = f"{fd}.inheritedTenantContextDirs[{idx}]"
            if not isinstance(item, dict):
                raise gate_error("invalid_inherited_entry", f"Expected object at {ifd}.")
            require_exact_keys(item, {"legacyPath"}, {"legacyPath"}, ifd)
            lp = _validate_str_value(item["legacyPath"], f"{ifd}.legacyPath")
            inherited_paths.append(lp)
        if inherited_paths != expected_inherited:
            raise gate_error("inherited_rejection_drift", f"inheritedTenantContextDirs does not match tenant intersection at {fd}.")

        orphan_entries = _parse_dir_mapping_list(
            m["orphanRejectedTenantContextDirs"],
            f"{fd}.orphanRejectedTenantContextDirs",
            allow_dangling_flag=True,
        )
        # Reject any user-supplied override that conflicts with a tenant-owned entry.
        for lp, _, _ in orphan_entries:
            if lp in tenant_dir_map:
                raise gate_error(
                    "tenant_rejection_conflict",
                    f"User mapping duplicates a tenant-owned path; tenant mapping must be reused at {fd}.",
                )
        if [e[0] for e in orphan_entries] != expected_orphans:
            raise gate_error("orphan_rejection_mismatch", f"orphanRejectedTenantContextDirs keys/order do not match source at {fd}.")

        orphan_map: Dict[str, Tuple[str, str]] = {}
        dangling_count = 0
        for idx, (lp, target, allow_dangling) in enumerate(orphan_entries):
            ofd = f"{fd}.orphanRejectedTenantContextDirs[{idx}]"
            verify_referenced_env_unchanged(target[0], ofd)
            is_dangling = _check_env_access_for_orphan_rejection(
                snapshot.environments, target[0], row.tenant_id, allow_dangling, ofd
            )
            if is_dangling:
                dangling_count += 1
            if target in tenant_target_set:
                raise gate_error(
                    "orphan_rejection_collides_with_tenant",
                    f"Orphan rejection mapped onto a different active tenant AgentCwd at {ofd}.",
                )
            orphan_map[lp] = target

        # Reconstruct rejectedTenantContextDirs in exact source order.
        rejected_seen: Set[Tuple[str, str]] = set()
        mapped_rejected: List[Tuple[str, str]] = []
        reused_count = 0
        for idx, lp in enumerate(source_rejected):
            if lp in tenant_dir_map:
                target = tenant_dir_map[lp]
                reused_count += 1
            else:
                target = orphan_map[lp]
            if target in rejected_seen:
                raise gate_error("mapping_collision", f"Two rejected paths collided onto the same AgentCwd at {fd}.rejected[{idx}].")
            rejected_seen.add(target)
            mapped_rejected.append(target)

        custom_entries = _parse_dir_mapping_list(m["userCustomContextDirs"], f"{fd}.userCustomContextDirs")
        if [e[0] for e in custom_entries] != source_custom:
            raise gate_error("mapping_order_or_set_mismatch", f"userCustomContextDirs keys/order do not match source at {fd}.")

        custom_seen: Set[Tuple[str, str]] = set()
        mapped_custom: List[Tuple[str, str]] = []
        for idx, (_, target, _) in enumerate(custom_entries):
            cfd = f"{fd}.userCustomContextDirs[{idx}]"
            verify_referenced_env_unchanged(target[0], cfd)
            _check_env_access_for_user(snapshot.environments, target[0], row.tenant_id, uid, cfd)
            if target in custom_seen:
                raise gate_error("mapping_collision", f"Two custom paths collided onto the same AgentCwd at {cfd}.")
            custom_seen.add(target)
            mapped_custom.append(target)

        new_patch = _rewrite_patch_default_workspace(row.settings_json, default_env, default_ws_target)
        _assert_unrelated_patch_unchanged(row.settings_json, new_patch, fd)
        wire_patch = validate_patch_to_wire(new_patch, f"{fd}.newSettingsJson", mode="target")
        wire_bytes = measure_user_layer_bytes(wire_patch, mapped_rejected, mapped_custom)
        if wire_bytes > SHARED_SETTINGS_LAYER_MAX_BYTES:
            raise gate_error("budget_exceeded", f"User layer exceeds {SHARED_SETTINGS_LAYER_MAX_BYTES} bytes at {fd} ({wire_bytes}).")

        new_rej_json: List[Any] = [cwd_to_dict(c) for c in mapped_rejected]
        new_cus_json: List[Any] = [cwd_to_dict(c) for c in mapped_custom]
        changed = (
            canonical_json_bytes(row.settings_json) != canonical_json_bytes(new_patch)
            or canonical_json_bytes(row.rejected_dirs_json) != canonical_json_bytes(new_rej_json)
            or canonical_json_bytes(row.custom_dirs_json) != canonical_json_bytes(new_cus_json)
        )
        if changed and row.revision >= LONG_MAX:
            raise gate_error("revision_overflow", f"User revision reached LONG_MAX at {fd}.")
        new_rev = row.revision + 1 if changed else row.revision

        eff = effective_context_dirs(tenant_mapped_lists.get(row.tenant_id, []), mapped_rejected, mapped_custom)
        eff_hash = sha256_hex(canonical_json_bytes([cwd_to_dict(c) for c in eff]))

        user_updates.append(PlannedUserUpdate(
            user_id=uid,
            tenant_id=row.tenant_id,
            expected_revision=row.revision,
            new_revision=new_rev,
            changed=changed,
            old_settings_json=row.settings_json,
            old_rejected_dirs_json=row.rejected_dirs_json,
            old_custom_dirs_json=row.custom_dirs_json,
            new_settings_json=new_patch,
            new_rejected_dirs=mapped_rejected,
            new_custom_dirs=mapped_custom,
            wire_bytes=wire_bytes,
            reused_tenant_rejections=reused_count,
            orphan_rejections=len(orphan_entries),
            dangling_env_rejections=dangling_count,
            effective_count=len(eff),
            effective_sha256=eff_hash,
        ))
        target_users[uid] = UserSettingsRow(uid, row.tenant_id, new_rev, row.updated_at, new_patch, new_rej_json, new_cus_json)

    target_snapshot = SnapshotData(SCHEMA_VERSION, snapshot.environments, target_tenants, target_users)
    # Independent target-side verification of the complete migrated snapshot.
    verify_target_snapshot(target_snapshot)
    return MigrationPlan(live_digest, tenant_updates, user_updates, target_snapshot)


def verify_target_snapshot(snapshot: SnapshotData) -> Dict[str, Any]:
    if snapshot.schema_version != SCHEMA_VERSION:
        raise gate_error("schema_version_mismatch", f"Expected schemaVersion {SCHEMA_VERSION}, got {snapshot.schema_version}.")

    tenant_max = 0
    tenant_count = 0
    for tid in sorted(snapshot.tenants.keys()):
        row = snapshot.tenants[tid]
        fd = f"tenant[{tid}]"
        if "defaultEnvironment" in row.settings_json:
            raise gate_error("legacy_residue", f"Residual defaultEnvironment key at {fd}.")
        wire_patch = validate_patch_to_wire(row.settings_json, f"{fd}.settingsJson", mode="target")
        if not isinstance(row.context_dirs_json, list):
            raise gate_error("invalid_dirs_json", f"contextDirsJson must be array at {fd}.")
        seen: Set[Tuple[str, str]] = set()
        dirs: List[Tuple[str, str]] = []
        for idx, item in enumerate(row.context_dirs_json):
            if isinstance(item, str):
                raise gate_error("legacy_residue", f"Residual string directory entry at {fd}.contextDirsJson[{idx}].")
            cwd = validate_agent_cwd(item, f"{fd}.contextDirsJson[{idx}]")
            if cwd in seen:
                raise gate_error("duplicate_target_dir", f"Duplicate AgentCwd at {fd}.contextDirsJson[{idx}].")
            seen.add(cwd)
            dirs.append(cwd)
        b = measure_tenant_layer_bytes(wire_patch, dirs)
        if b > SHARED_SETTINGS_LAYER_MAX_BYTES:
            raise gate_error("budget_exceeded", f"Tenant layer exceeds {SHARED_SETTINGS_LAYER_MAX_BYTES} bytes at {fd} ({b}).")
        tenant_max = max(tenant_max, b)
        tenant_count += 1

    user_max = 0
    user_count = 0
    for uid in sorted(snapshot.users.keys()):
        row = snapshot.users[uid]
        fd = f"user[{uid}]"
        if "defaultEnvironment" in row.settings_json:
            raise gate_error("legacy_residue", f"Residual defaultEnvironment key at {fd}.")
        wire_patch = validate_patch_to_wire(row.settings_json, f"{fd}.settingsJson", mode="target")
        parsed_lists: List[List[Tuple[str, str]]] = []
        for list_name, raw_list in (
            ("rejectedTenantContextDirsJson", row.rejected_dirs_json),
            ("customContextDirsJson", row.custom_dirs_json),
        ):
            if not isinstance(raw_list, list):
                raise gate_error("invalid_dirs_json", f"{list_name} must be array at {fd}.")
            seen = set()
            parsed: List[Tuple[str, str]] = []
            for idx, item in enumerate(raw_list):
                if isinstance(item, str):
                    raise gate_error("legacy_residue", f"Residual string directory entry at {fd}.{list_name}[{idx}].")
                cwd = validate_agent_cwd(item, f"{fd}.{list_name}[{idx}]")
                if cwd in seen:
                    raise gate_error("duplicate_target_dir", f"Duplicate AgentCwd at {fd}.{list_name}[{idx}].")
                seen.add(cwd)
                parsed.append(cwd)
            parsed_lists.append(parsed)
        b = measure_user_layer_bytes(wire_patch, parsed_lists[0], parsed_lists[1])
        if b > SHARED_SETTINGS_LAYER_MAX_BYTES:
            raise gate_error("budget_exceeded", f"User layer exceeds {SHARED_SETTINGS_LAYER_MAX_BYTES} bytes at {fd} ({b}).")
        user_max = max(user_max, b)
        user_count += 1

    return {
        "schema_version": snapshot.schema_version,
        "tenant_rows": tenant_count,
        "tenant_max_bytes": tenant_max,
        "user_rows": user_count,
        "user_max_bytes": user_max,
        "layer_max_budget_bytes": SHARED_SETTINGS_LAYER_MAX_BYTES,
        "legacy_residue": 0,
    }


# ---------------------------------------------------------------------------
# PostgreSQL offline session (mirrors scripts/maintenance/v30-to-v31.py)
# ---------------------------------------------------------------------------

def quote_pg_ident(ident: str) -> str:
    if not ident or "\x00" in ident:
        raise ToolError("invalid_identifier", "PostgreSQL identifier must be non-empty without NUL.")
    return '"' + ident.replace('"', '""') + '"'


def sql_lit(value: str) -> str:
    if "\x00" in value:
        raise ToolError("invalid_sql_literal", "SQL literal must not contain NUL.")
    return "'" + value.replace("'", "''") + "'"


def utf8_to_hex(text: str) -> str:
    try:
        return text.encode("utf-8", errors="strict").hex()
    except UnicodeEncodeError as exc:
        raise ToolError("invalid_utf8_encode", "Failed to encode text as UTF-8.") from exc


def hex_to_utf8(hex_text: str) -> str:
    if not HEX_RE.fullmatch(hex_text):
        raise ToolError("invalid_hex", "Invalid hex string received from psql.")
    try:
        return bytes.fromhex(hex_text).decode("utf-8", errors="strict")
    except (ValueError, UnicodeDecodeError) as exc:
        raise ToolError("invalid_utf8_hex", "Invalid UTF-8 hex received from psql.") from exc


def sql_hex_text(text: str) -> str:
    return f"pg_catalog.convert_from(pg_catalog.decode('{utf8_to_hex(text)}', 'hex'), 'UTF8')"


def sql_hex_jsonb(value: Any) -> str:
    return f"{sql_hex_text(json_dumps_pg(value))}::jsonb"


class PsqlSession:
    def __init__(self, args: argparse.Namespace) -> None:
        self._cmd = [
            args.psql_bin,
            "-X",
            "-w",
            "-q",
            "-t",
            "-A",
            "-v", "ON_ERROR_STOP=1",
            "--pset=pager=off",
            "--pset=footer=off",
            "-F", "\t",
        ]
        if args.database_url:
            self._cmd.append(args.database_url)
        else:
            if args.pg_host:
                self._cmd.extend(["-h", args.pg_host])
            if args.pg_port is not None:
                self._cmd.extend(["-p", str(args.pg_port)])
            self._cmd.extend(["-d", args.target_database])
            if args.pg_user:
                self._cmd.extend(["-U", args.pg_user])

        self._env = os.environ.copy()
        if args.pg_sslmode:
            self._env["PGSSLMODE"] = args.pg_sslmode
        self._proc: Optional[subprocess.Popen[bytes]] = None
        self._stderr_chunks: List[bytes] = []
        self._stderr_bytes = 0
        self._stderr_cap = 128 * 1024
        self._stderr_thread: Optional[threading.Thread] = None
        self._seq = 0
        self._closed = False
        self._committed = False
        self._commit_in_flight = False

    def __enter__(self) -> PsqlSession:
        self._proc = subprocess.Popen(
            self._cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=self._env,
            bufsize=0,
        )
        self._stderr_thread = threading.Thread(target=self._drain_stderr, daemon=True)
        self._stderr_thread.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close(graceful=self._committed and exc_type is None)

    def _drain_stderr(self) -> None:
        assert self._proc is not None and self._proc.stderr is not None
        while True:
            chunk = self._proc.stderr.read(4096)
            if not chunk:
                break
            if self._stderr_bytes < self._stderr_cap:
                keep = chunk[: self._stderr_cap - self._stderr_bytes]
                self._stderr_chunks.append(keep)
                self._stderr_bytes += len(keep)

    def _stderr_summary(self) -> str:
        if self._stderr_thread is not None:
            self._stderr_thread.join(timeout=2.0)
        text = b"".join(self._stderr_chunks).decode("utf-8", errors="replace").strip()
        lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
        if not lines:
            return "(no stderr)"
        # Emit only a short prefix; SQL errors in this script never embed raw paths or payloads.
        return lines[0][:240]

    def query(self, sql: str) -> List[str]:
        if self._closed or self._proc is None or self._proc.stdin is None or self._proc.stdout is None:
            raise ToolError("psql_closed", "psql session is closed.")
        self._seq += 1
        sentinel = f"{SENTINEL_PREFIX}{self._seq}__"
        payload = f"{sql.rstrip()}\n\\echo {sentinel}\n".encode("utf-8")
        try:
            self._proc.stdin.write(payload)
            self._proc.stdin.flush()
        except BrokenPipeError as exc:
            rc = self.close(graceful=False)
            raise ToolError(
                "psql_error",
                f"psql terminated (exit={rc}): {self._stderr_summary()}",
                unknown_outcome=self._commit_in_flight,
            ) from exc
        rows: List[str] = []
        while True:
            raw_line = self._proc.stdout.readline()
            if not raw_line:
                rc = self.close(graceful=False)
                raise ToolError(
                    "psql_error",
                    f"psql closed stdout unexpectedly (exit={rc}): {self._stderr_summary()}",
                    unknown_outcome=self._commit_in_flight,
                )
            line = raw_line.decode("utf-8", errors="strict").rstrip("\r\n")
            if line == sentinel:
                return rows
            rows.append(line)

    def exec(self, sql: str) -> None:
        out = self.query(sql)
        if out:
            raise ToolError("unexpected_psql_output", f"Expected no output, received {len(out)} line(s).")

    def scalar(self, sql: str) -> str:
        out = self.query(sql)
        if len(out) != 1:
            raise ToolError("unexpected_scalar_rowcount", f"Expected 1 row, received {len(out)}.")
        return out[0]

    def commit(self) -> None:
        self._commit_in_flight = True
        try:
            self.exec("COMMIT;")
        except ToolError as exc:
            raise ToolError("commit_outcome_unknown", str(exc), exit_code=3, unknown_outcome=True) from exc
        self._committed = True
        self._commit_in_flight = False
        rc = self.close(graceful=True)
        if rc != 0:
            raise ToolError(
                "commit_outcome_unknown",
                f"psql exited with code {rc} after COMMIT: {self._stderr_summary()}",
                exit_code=3,
                unknown_outcome=True,
            )

    def rollback_and_close(self) -> None:
        if not self._closed and not self._committed and self._proc is not None and self._proc.poll() is None:
            try:
                self.exec("ROLLBACK;")
            except ToolError:
                pass
        self.close(graceful=True)

    def close(self, *, graceful: bool) -> int:
        if self._closed:
            return self._proc.returncode if self._proc is not None and self._proc.returncode is not None else 0
        self._closed = True
        if self._proc is None:
            return 0
        if self._proc.stdin is not None:
            try:
                if graceful:
                    self._proc.stdin.write(b"\\q\n")
                    self._proc.stdin.flush()
                self._proc.stdin.close()
            except OSError:
                pass
        try:
            rc = self._proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self._proc.terminate()
            try:
                rc = self._proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self._proc.kill()
                rc = self._proc.wait(timeout=5)
        if self._stderr_thread is not None:
            self._stderr_thread.join(timeout=2.0)
        if self._proc.stdout is not None:
            self._proc.stdout.close()
        if self._proc.stderr is not None:
            self._proc.stderr.close()
        return rc


def _hash_lane_agg(expr_sql: str) -> str:
    h = f"pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to({expr_sql}, 'UTF8')), 'hex')"
    return (
        f"COALESCE(pg_catalog.sum(('x' || pg_catalog.substr({h}, 1, 15))::bit(60)::bigint::numeric)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 1, 16))::bit(64)::bigint)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 17, 16))::bit(64)::bigint)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 33, 16))::bit(64)::bigint)::text, '0') || ':' || "
        f"COALESCE(pg_catalog.bit_xor(('x' || pg_catalog.substr({h}, 49, 16))::bit(64)::bigint)::text, '0')"
    )


def capture_pg_reference_digests(db: PsqlSession, schema_q: str) -> Dict[str, str]:
    specs = {
        "schema_version": f"SELECT pg_catalog.count(*)::text || ':' || {_hash_lane_agg('singleton::text || chr(31) || version::text')} FROM {schema_q}.schema_version;",
        "tenants": (
            f"SELECT pg_catalog.count(*)::text || ':' || "
            f"{_hash_lane_agg('pg_catalog.jsonb_build_array(tenant_id, name, created_at, updated_at, deleting_at)::text')} "
            f"FROM {schema_q}.tenants;"
        ),
        "users": (
            f"SELECT pg_catalog.count(*)::text || ':' || "
            f"{_hash_lane_agg('pg_catalog.jsonb_build_array(user_id, tenant_id, username, email, email_verified_at, display_name, password_hash, password_updated_at, tenant_role, deleting_at, created_at)::text')} "
            f"FROM {schema_q}.users;"
        ),
        "cloud_environments": (
            f"SELECT pg_catalog.count(*)::text || ':' || "
            f"{_hash_lane_agg('pg_catalog.jsonb_build_array(environment_id, owner_kind, tenant_id, user_id, display_name, custom_display_name, os_platform, hostname, auto_detected_shells_json, host_default_shell, revoked_at, last_heartbeat_at, created_at, next_connection_generation)::text')} "
            f"FROM {schema_q}.cloud_environments;"
        ),
    }
    return {name: db.scalar(sql) for name, sql in specs.items()}


def preflight_and_lock_pg(db: PsqlSession, args: argparse.Namespace, *, apply_mode: bool) -> None:
    schema_lit = sql_lit(args.target_schema)
    db_lit = sql_lit(args.target_database)
    schema_q = quote_pg_ident(args.target_schema)

    if apply_mode:
        db.exec("BEGIN TRANSACTION ISOLATION LEVEL READ COMMITTED;")
    else:
        db.exec("BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;")
    db.exec("SET LOCAL search_path = pg_catalog, pg_temp;")
    db.exec(f"SET LOCAL lock_timeout = {sql_lit(args.lock_timeout)};")
    db.exec(f"SET LOCAL statement_timeout = {sql_lit(args.statement_timeout)};")
    db.exec(f"SET LOCAL idle_in_transaction_session_timeout = {sql_lit(args.idle_in_tx_timeout)};")
    db.exec("SET LOCAL row_security = on;")
    db.exec("SET LOCAL TimeZone = 'UTC';")

    db.exec(
        f"""
        DO $preflight$
        DECLARE
            v_target_db TEXT := {db_lit};
            v_target_schema TEXT := {schema_lit};
            v_ns_oid OID;
            v_bad_grantee TEXT;
        BEGIN
            IF pg_catalog.current_database() IS DISTINCT FROM v_target_db THEN
                RAISE EXCEPTION 'Target database mismatch';
            END IF;
            IF v_target_schema = '' OR v_target_schema LIKE 'pg\\_%' OR v_target_schema = 'information_schema' THEN
                RAISE EXCEPTION 'Invalid target schema';
            END IF;
            SELECT oid INTO v_ns_oid FROM pg_catalog.pg_namespace WHERE nspname = v_target_schema;
            IF v_ns_oid IS NULL THEN
                RAISE EXCEPTION 'Target schema does not exist';
            END IF;
            IF pg_catalog.has_schema_privilege('public', v_ns_oid, 'CREATE') THEN
                RAISE EXCEPTION 'Untrusted schema: PUBLIC holds CREATE';
            END IF;
            SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE COALESCE(r.rolname, a.grantee::text) END
            INTO v_bad_grantee
            FROM pg_catalog.pg_namespace n
            CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a
            LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
            WHERE n.oid = v_ns_oid
              AND a.privilege_type = 'CREATE'
              AND (a.grantee = 0 OR (NOT COALESCE(r.rolsuper, FALSE) AND NOT pg_catalog.pg_has_role(a.grantee, n.nspowner, 'USAGE')))
            LIMIT 1;
            IF v_bad_grantee IS NOT NULL THEN
                RAISE EXCEPTION 'Untrusted schema: unauthorized role holds CREATE';
            END IF;
            PERFORM pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', v_target_schema), TRUE);
            IF pg_catalog.current_schema() IS DISTINCT FROM v_target_schema THEN
                RAISE EXCEPTION 'Failed to select target schema';
            END IF;
        END $preflight$;
        """
    )

    if apply_mode:
        # Fixed lock hierarchy: schema_version -> tenants -> users -> cloud_environments -> tenant settings -> user settings.
        db.exec(f"LOCK TABLE ONLY {schema_q}.schema_version IN SHARE MODE;")
        db.exec(f"LOCK TABLE ONLY {schema_q}.tenants IN SHARE MODE;")
        db.exec(f"LOCK TABLE ONLY {schema_q}.users IN SHARE MODE;")
        db.exec(f"LOCK TABLE ONLY {schema_q}.cloud_environments IN SHARE MODE;")
        db.exec(f"LOCK TABLE ONLY {schema_q}.tenant_shared_settings IN SHARE ROW EXCLUSIVE MODE;")
        db.exec(f"LOCK TABLE ONLY {schema_q}.user_shared_settings IN SHARE ROW EXCLUSIVE MODE;")

    db.exec(
        f"""
        DO $layout$
        DECLARE
            v_schema TEXT := {schema_lit};
            v_ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
            v_layouts JSONB := {sql_hex_jsonb(EXPECTED_COLUMNS)};
            v_require_owner BOOLEAN := {'TRUE' if apply_mode else 'FALSE'};
            v_tbl TEXT;
            v_oid OID;
            v_rls BOOLEAN;
            v_owner OID;
            v_actual JSONB;
            v_cnt BIGINT;
            v_ver INTEGER;
        BEGIN
            IF pg_catalog.current_setting('row_security') IS DISTINCT FROM 'on' THEN
                RAISE EXCEPTION 'row_security must remain on';
            END IF;
            FOREACH v_tbl IN ARRAY ARRAY['schema_version', 'tenants', 'users', 'cloud_environments', 'tenant_shared_settings', 'user_shared_settings'] LOOP
                SELECT c.oid, c.relrowsecurity, c.relowner
                INTO v_oid, v_rls, v_owner
                FROM pg_catalog.pg_class c
                WHERE c.relnamespace = v_ns_oid AND c.relname = v_tbl AND c.relkind = 'r' AND c.relpersistence = 'p';
                IF v_oid IS NULL THEN
                    RAISE EXCEPTION 'Missing required ordinary table %', v_tbl;
                END IF;
                IF v_rls THEN
                    RAISE EXCEPTION 'Unexpected RLS enabled on table %', v_tbl;
                END IF;
                IF v_require_owner AND v_tbl IN ('tenant_shared_settings', 'user_shared_settings')
                   AND v_owner IS DISTINCT FROM current_user::regrole THEN
                    RAISE EXCEPTION 'Apply requires table owner role on %', v_tbl;
                END IF;
                SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
                INTO v_actual
                FROM pg_catalog.pg_attribute a
                JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
                WHERE a.attrelid = v_oid AND a.attnum > 0 AND NOT a.attisdropped;
                IF v_actual IS DISTINCT FROM (v_layouts->v_tbl) THEN
                    RAISE EXCEPTION 'Unexpected column layout on table %', v_tbl;
                END IF;
            END LOOP;
            SELECT pg_catalog.count(*) INTO v_cnt FROM {schema_q}.schema_version;
            IF v_cnt <> 1 OR NOT EXISTS (SELECT 1 FROM {schema_q}.schema_version WHERE singleton IS TRUE) THEN
                RAISE EXCEPTION 'Expected single singleton=true schema_version row';
            END IF;
            IF NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = v_ns_oid AND c.relname = 'schema_version'
                  AND k.convalidated AND k.contype = 'p'
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
            ) OR NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                WHERE c.relnamespace = v_ns_oid AND c.relname = 'schema_version'
                  AND k.convalidated AND k.contype = 'c'
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
            ) THEN
                RAISE EXCEPTION 'Invalid schema_version constraints';
            END IF;
            SELECT version INTO STRICT v_ver FROM {schema_q}.schema_version WHERE singleton IS TRUE;
            IF v_ver <> {SCHEMA_VERSION} THEN
                RAISE EXCEPTION 'Expected schema_version %, found %', {SCHEMA_VERSION}, v_ver;
            END IF;
        END $layout$;
        """
    )


def read_pg_snapshot(db: PsqlSession, schema_q: str) -> SnapshotData:
    envs: Dict[str, EnvRecord] = {}
    env_rows = db.query(
        f"""
        SELECT
            pg_catalog.encode(pg_catalog.convert_to(environment_id, 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(COALESCE(NULLIF(pg_catalog.btrim(custom_display_name), ''), display_name), 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(owner_kind, 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(tenant_id, 'UTF8'), 'hex'),
            CASE WHEN user_id IS NULL THEN '' ELSE pg_catalog.encode(pg_catalog.convert_to(user_id, 'UTF8'), 'hex') END,
            CASE WHEN revoked_at IS NOT NULL THEN '1' ELSE '0' END
        FROM {schema_q}.cloud_environments
        ORDER BY environment_id;
        """
    )
    for line in env_rows:
        parts = line.split("\t")
        if len(parts) != 6:
            raise ToolError("unexpected_column_count", "Unexpected column count reading cloud_environments.")
        env_id = hex_to_utf8(parts[0])
        display_name = hex_to_utf8(parts[1])
        owner_kind = hex_to_utf8(parts[2])
        tenant_id = hex_to_utf8(parts[3])
        user_id = hex_to_utf8(parts[4]) if parts[4] != "" else None
        if parts[5] not in ("0", "1"):
            raise ToolError("unexpected_bool_flag", "Unexpected revoked flag reading cloud_environments.")
        envs[env_id] = EnvRecord(env_id, display_name, owner_kind, tenant_id, user_id, parts[5] == "1")

    tenants: Dict[str, TenantSettingsRow] = {}
    tenant_rows = db.query(
        f"""
        SELECT
            pg_catalog.encode(pg_catalog.convert_to(tenant_id, 'UTF8'), 'hex'),
            revision::text,
            pg_catalog.encode(pg_catalog.convert_to(pg_catalog.to_char(updated_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'), 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(settings_json::text, 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(context_dirs_json::text, 'UTF8'), 'hex')
        FROM {schema_q}.tenant_shared_settings
        ORDER BY tenant_id;
        """
    )
    for line in tenant_rows:
        parts = line.split("\t")
        if len(parts) != 5:
            raise ToolError("unexpected_column_count", "Unexpected column count reading tenant_shared_settings.")
        tid = hex_to_utf8(parts[0])
        rev = int(parts[1])
        if rev < 1 or rev > LONG_MAX:
            raise gate_error("invalid_revision", f"Invalid tenant revision for tenant[{tid}].")
        updated_at = hex_to_utf8(parts[2])
        settings_val = strict_json_loads(hex_to_utf8(parts[3]), f"tenant[{tid}].settings_json")
        dirs_val = strict_json_loads(hex_to_utf8(parts[4]), f"tenant[{tid}].context_dirs_json")
        if not isinstance(settings_val, dict) or not isinstance(dirs_val, list):
            raise gate_error("invalid_tenant_json_types", f"Unexpected JSON column type for tenant[{tid}].")
        tenants[tid] = TenantSettingsRow(tid, rev, updated_at, settings_val, dirs_val)

    users: Dict[str, UserSettingsRow] = {}
    user_rows = db.query(
        f"""
        SELECT
            pg_catalog.encode(pg_catalog.convert_to(s.user_id, 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(u.tenant_id, 'UTF8'), 'hex'),
            s.revision::text,
            pg_catalog.encode(pg_catalog.convert_to(pg_catalog.to_char(s.updated_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'), 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(s.settings_json::text, 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(s.rejected_tenant_context_dirs_json::text, 'UTF8'), 'hex'),
            pg_catalog.encode(pg_catalog.convert_to(s.custom_context_dirs_json::text, 'UTF8'), 'hex')
        FROM {schema_q}.user_shared_settings s
        JOIN {schema_q}.users u ON u.user_id = s.user_id
        ORDER BY s.user_id;
        """
    )
    for line in user_rows:
        parts = line.split("\t")
        if len(parts) != 7:
            raise ToolError("unexpected_column_count", "Unexpected column count reading user_shared_settings.")
        uid = hex_to_utf8(parts[0])
        tid = hex_to_utf8(parts[1])
        rev = int(parts[2])
        if rev < 1 or rev > LONG_MAX:
            raise gate_error("invalid_revision", f"Invalid user revision for user[{uid}].")
        updated_at = hex_to_utf8(parts[3])
        settings_val = strict_json_loads(hex_to_utf8(parts[4]), f"user[{uid}].settings_json")
        rej_val = strict_json_loads(hex_to_utf8(parts[5]), f"user[{uid}].rejected_tenant_context_dirs_json")
        cus_val = strict_json_loads(hex_to_utf8(parts[6]), f"user[{uid}].custom_context_dirs_json")
        if not isinstance(settings_val, dict) or not isinstance(rej_val, list) or not isinstance(cus_val, list):
            raise gate_error("invalid_user_json_types", f"Unexpected JSON column type for user[{uid}].")
        users[uid] = UserSettingsRow(uid, tid, rev, updated_at, settings_val, rej_val, cus_val)

    return SnapshotData(SCHEMA_VERSION, envs, tenants, users)


def apply_plan_to_pg(db: PsqlSession, schema_q: str, plan: MigrationPlan) -> None:
    statements: List[str] = []
    for t in plan.tenant_updates:
        if not t.changed:
            continue
        new_dirs_json = [cwd_to_dict(c) for c in t.new_context_dirs]
        statements.append(
            f"""
            UPDATE {schema_q}.tenant_shared_settings
            SET settings_json = {sql_hex_jsonb(t.new_settings_json)},
                context_dirs_json = {sql_hex_jsonb(new_dirs_json)},
                revision = revision + 1,
                updated_at = pg_catalog.clock_timestamp()
            WHERE tenant_id = {sql_hex_text(t.tenant_id)}
              AND revision = {t.expected_revision}
              AND revision < {LONG_MAX}
              AND settings_json = {sql_hex_jsonb(t.old_settings_json)}
              AND context_dirs_json = {sql_hex_jsonb(t.old_context_dirs_json)};
            GET DIAGNOSTICS v_cnt = ROW_COUNT;
            IF v_cnt <> 1 THEN
                RAISE EXCEPTION 'Tenant conditional update mismatch';
            END IF;
            """
        )
    for u in plan.user_updates:
        if not u.changed:
            continue
        new_rej_json = [cwd_to_dict(c) for c in u.new_rejected_dirs]
        new_cus_json = [cwd_to_dict(c) for c in u.new_custom_dirs]
        statements.append(
            f"""
            UPDATE {schema_q}.user_shared_settings
            SET settings_json = {sql_hex_jsonb(u.new_settings_json)},
                rejected_tenant_context_dirs_json = {sql_hex_jsonb(new_rej_json)},
                custom_context_dirs_json = {sql_hex_jsonb(new_cus_json)},
                revision = revision + 1,
                updated_at = pg_catalog.clock_timestamp()
            WHERE user_id = {sql_hex_text(u.user_id)}
              AND revision = {u.expected_revision}
              AND revision < {LONG_MAX}
              AND settings_json = {sql_hex_jsonb(u.old_settings_json)}
              AND rejected_tenant_context_dirs_json = {sql_hex_jsonb(u.old_rejected_dirs_json)}
              AND custom_context_dirs_json = {sql_hex_jsonb(u.old_custom_dirs_json)};
            GET DIAGNOSTICS v_cnt = ROW_COUNT;
            IF v_cnt <> 1 THEN
                RAISE EXCEPTION 'User conditional update mismatch';
            END IF;
            """
        )
    if statements:
        body = "\n".join(statements)
        db.exec(f"DO $apply$\nDECLARE v_cnt INTEGER;\nBEGIN\n{body}\nEND $apply$;")


# ---------------------------------------------------------------------------
# CLI wiring
# ---------------------------------------------------------------------------

def _add_pg_args(parser: argparse.ArgumentParser, *, required: bool) -> None:
    parser.add_argument("--target-database", required=required, help="Explicit PostgreSQL database name to verify.")
    parser.add_argument("--target-schema", required=required, help="Explicit PostgreSQL schema name to verify.")
    parser.add_argument("--database-url", help="PostgreSQL DSN (credentials via .pgpass or PGPASSWORD).")
    parser.add_argument("--pg-host")
    parser.add_argument("--pg-port", type=int)
    parser.add_argument("--pg-user")
    parser.add_argument("--pg-sslmode")
    parser.add_argument("--psql-bin", default="psql")
    parser.add_argument("--lock-timeout", default="30s")
    parser.add_argument("--statement-timeout", default="420s")
    parser.add_argument("--idle-in-tx-timeout", default="120s")


def _validate_pg_args(parser: argparse.ArgumentParser, args: argparse.Namespace) -> None:
    if not args.target_database or "\x00" in args.target_database:
        parser.error("--target-database is required and must not contain NUL when reading PostgreSQL.")
    if (
        not args.target_schema
        or "\x00" in args.target_schema
        or args.target_schema.startswith("pg_")
        or args.target_schema == "information_schema"
    ):
        parser.error("--target-schema must be an explicit non-system schema name.")
    if not DURATION_RE.fullmatch(args.lock_timeout):
        parser.error("--lock-timeout must match ^[0-9]+(ms|s|min)$.")
    if not ZERO_OR_DURATION_RE.fullmatch(args.statement_timeout):
        parser.error("--statement-timeout must match ^(0|[0-9]+(ms|s|min))$.")
    if not ZERO_OR_DURATION_RE.fullmatch(args.idle_in_tx_timeout):
        parser.error("--idle-in-tx-timeout must match ^(0|[0-9]+(ms|s|min))$.")
    if args.pg_port is not None and not (1 <= args.pg_port <= 65535):
        parser.error("--pg-port must be between 1 and 65535.")


def _has_any_pg_flag(args: argparse.Namespace) -> bool:
    return any([
        getattr(args, "target_database", None),
        getattr(args, "target_schema", None),
        getattr(args, "database_url", None),
        getattr(args, "pg_host", None),
        getattr(args, "pg_port", None) is not None,
        getattr(args, "pg_user", None),
        getattr(args, "pg_sslmode", None),
    ])


def _load_source_from_args(
    parser: argparse.ArgumentParser,
    args: argparse.Namespace,
) -> SnapshotData:
    has_file = bool(args.input_snapshot)
    has_pg = _has_any_pg_flag(args)
    if has_file == has_pg:
        parser.error("Specify exactly one source: --input-snapshot OR PostgreSQL flags (--target-database / --target-schema).")
    if has_file:
        return load_snapshot_file(args.input_snapshot)
    _validate_pg_args(parser, args)
    with PsqlSession(args) as db:
        try:
            preflight_and_lock_pg(db, args, apply_mode=False)
            return read_pg_snapshot(db, quote_pg_ident(args.target_schema))
        finally:
            db.rollback_and_close()


def parse_args(argv: Optional[Sequence[str]] = None) -> Tuple[argparse.ArgumentParser, argparse.Namespace]:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)

    p_export = sub.add_parser("export", help="Export editable mode-0600 manual-mapping template.")
    p_export.add_argument("--input-snapshot", help="Synthetic/offline snapshot JSON file.")
    _add_pg_args(p_export, required=False)
    p_export.add_argument("--output", required=True, help="Output path for mapping template JSON (written mode 0600).")
    p_export.add_argument("--force", action="store_true", help="Allow overwriting an existing --output file.")
    p_export.add_argument("--report-json", help="Optional sanitized mode-0600 reconciliation report JSON.")

    p_check = sub.add_parser("check", help="Validate filled mapping without modifying any database.")
    p_check.add_argument("--mapping", required=True, help="Filled manual-mapping JSON file.")
    p_check.add_argument("--input-snapshot", help="Synthetic/offline snapshot JSON file.")
    _add_pg_args(p_check, required=False)
    p_check.add_argument("--output-snapshot", help="Optional output path for migrated snapshot JSON (mode 0600).")
    p_check.add_argument("--force", action="store_true", help="Allow overwriting --output-snapshot.")
    p_check.add_argument("--report-json", help="Optional sanitized mode-0600 reconciliation report JSON.")

    p_apply = sub.add_parser("apply", help="Apply validated mapping to PostgreSQL (dry-run ROLLBACK unless --apply).")
    p_apply.add_argument("--mapping", required=True, help="Filled manual-mapping JSON file.")
    _add_pg_args(p_apply, required=True)
    p_apply.add_argument("--apply", action="store_true", help="Commit updates in one locked transaction (schema stays v32).")
    p_apply.add_argument("--report-json", help="Optional sanitized mode-0600 reconciliation report JSON.")

    p_verify = sub.add_parser("verify", help="Verify zero legacy residues, target shape, and 1 MiB wire budget.")
    p_verify.add_argument("--input-snapshot", help="Synthetic/offline target snapshot JSON file.")
    _add_pg_args(p_verify, required=False)
    p_verify.add_argument("--report-json", help="Optional sanitized mode-0600 reconciliation report JSON.")

    args = parser.parse_args(argv)
    return parser, args


def run(argv: Optional[Sequence[str]] = None) -> int:
    parser, args = parse_args(argv)
    report: Dict[str, Any] = {
        "command": args.command,
        "status": "error",
        "schema_version": SCHEMA_VERSION,
        "error_code": None,
        "error_message": None,
    }
    exit_code = 1
    try:
        if args.command == "export":
            snapshot = _load_source_from_args(parser, args)
            template = build_mapping_template(snapshot)
            atomic_write_json(args.output, template, mode=0o600, allow_overwrite=args.force)
            report.update({
                "status": "ok",
                "source_snapshot_sha256": template["sourceSnapshotSha256"],
                "tenant_rows": len(template["tenants"]),
                "user_rows": len(template["users"]),
                "environment_count": len(template["environments"]),
                "tenant_dir_entries": sum(len(t["contextDirs"]) for t in template["tenants"]),
                "user_inherited_rejections": sum(len(u["inheritedTenantContextDirs"]) for u in template["users"]),
                "user_orphan_rejections": sum(len(u["orphanRejectedTenantContextDirs"]) for u in template["users"]),
                "user_custom_dirs": sum(len(u["userCustomContextDirs"]) for u in template["users"]),
                "default_env_set_entries": (
                    sum(1 for t in template["tenants"] if t["defaultWorkspaceMapping"] is not None)
                    + sum(1 for u in template["users"] if u["defaultWorkspaceMapping"] is not None)
                ),
            })
            exit_code = 0

        elif args.command == "check":
            mapping = load_json_file(args.mapping, "mapping")
            snapshot = _load_source_from_args(parser, args)
            plan = build_and_validate_plan(snapshot, mapping)
            if args.output_snapshot:
                atomic_write_json(
                    args.output_snapshot,
                    plan.target_snapshot.to_snapshot_dict(),
                    mode=0o600,
                    allow_overwrite=args.force,
                )
            report.update({"status": "ok", "plan": plan.summary()})
            exit_code = 0

        elif args.command == "verify":
            snapshot = _load_source_from_args(parser, args)
            summary = verify_target_snapshot(snapshot)
            report.update({"status": "ok", "verification": summary})
            exit_code = 0

        elif args.command == "apply":
            _validate_pg_args(parser, args)
            mapping = load_json_file(args.mapping, "mapping")
            schema_q = quote_pg_ident(args.target_schema)
            report["mode"] = "apply" if args.apply else "dry-run"
            report["target_database"] = args.target_database
            report["target_schema"] = args.target_schema

            with PsqlSession(args) as db:
                try:
                    preflight_and_lock_pg(db, args, apply_mode=args.apply)
                    ref_before = capture_pg_reference_digests(db, schema_q)
                    before_snapshot = read_pg_snapshot(db, schema_q)
                    plan = build_and_validate_plan(before_snapshot, mapping)
                    report["plan"] = plan.summary()

                    if not args.apply:
                        report["status"] = "ok"
                        report["committed"] = False
                        exit_code = 0
                    else:
                        apply_plan_to_pg(db, schema_q, plan)
                        after_snapshot = read_pg_snapshot(db, schema_q)
                        verify_summary = verify_target_snapshot(after_snapshot)
                        ref_after = capture_pg_reference_digests(db, schema_q)

                        if ref_before != ref_after:
                            raise gate_error("reference_table_mutated", "Non-target reference tables changed unexpectedly.")
                        # Confirm every row matches the exact planned payload, ordering, and revision (unchanged rows keep updated_at too).
                        expected_digest = plan.target_snapshot.settings_digest()
                        actual_digest = after_snapshot.settings_digest()
                        if expected_digest != actual_digest:
                            raise gate_error("post_apply_digest_mismatch", "Re-read target settings digest differs from validated plan.")
                        changed_tenants = {t.tenant_id for t in plan.tenant_updates if t.changed}
                        for tid, b_row in before_snapshot.tenants.items():
                            if tid not in changed_tenants and after_snapshot.tenants[tid].updated_at != b_row.updated_at:
                                raise gate_error("unchanged_row_mutated", f"Unchanged tenant[{tid}] updated_at shifted.")
                        changed_users = {u.user_id for u in plan.user_updates if u.changed}
                        for uid, b_row in before_snapshot.users.items():
                            if uid not in changed_users and after_snapshot.users[uid].updated_at != b_row.updated_at:
                                raise gate_error("unchanged_row_mutated", f"Unchanged user[{uid}] updated_at shifted.")

                        db.commit()
                        report.update({
                            "status": "ok",
                            "committed": True,
                            "verification": verify_summary,
                            "invariants": {
                                "reference_tables_unchanged": True,
                                "post_apply_digest_matched": True,
                                "unchanged_rows_untouched": True,
                                "schema_version_preserved": True,
                            },
                        })
                        exit_code = 0
                finally:
                    db.rollback_and_close()

        else:
            parser.error(f"Unknown command: {args.command}")

    except ToolError as exc:
        report["error_code"] = exc.code
        report["error_message"] = str(exc)
        if exc.unknown_outcome:
            report["status"] = "outcome_unknown"
            exit_code = 3
        else:
            report["status"] = "blocked" if exc.exit_code == 2 else "error"
            exit_code = exc.exit_code
        print(f"ERROR [{exc.code}]: {exc}", file=sys.stderr)
    except Exception as exc:  # pragma: no cover - defensive fail-closed wrapper
        report["error_code"] = "unexpected_error"
        report["error_message"] = type(exc).__name__
        report["status"] = "error"
        exit_code = 1
        print(f"ERROR [unexpected_error]: {type(exc).__name__}", file=sys.stderr)
    finally:
        if getattr(args, "report_json", None):
            try:
                write_report(args.report_json, report)
            except OSError as exc:
                print(f"ERROR [report_write_failed]: {exc.strerror or type(exc).__name__}", file=sys.stderr)
                if exit_code == 0:
                    exit_code = 1

    return exit_code


if __name__ == "__main__":
    sys.exit(run())
