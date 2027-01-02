"""Strict OCI Distribution Spec v1.1.1 HTTP client for base inspection, exact-byte push, and anonymous read-back.

Implements H1.2 security and immutability boundaries:
- Publishes verified raw blob and manifest/index bytes verbatim without re-encoding, mediaType
  conversion, or recompression.
- Reuses existing blobs via `HEAD` and uploads missing blobs via registry upload sessions with
  digest verification.
- Uploads config/layers first, then child manifest (if index), then top-level manifest/index bound
  to immutable `<version>-<buildId>` tag; rejects overwriting any tag bound to a foreign digest.
- Sends credentials ONLY to the approved registry origin and its trusted HTTPS token realm; strips
  `Authorization` on any cross-origin redirect and forbids HTTPS->HTTP downgrade.
- Provides a zero-credential anonymous read-back verifier and base-image platform manifest inspector
  that never fabricates digests and never reads ambient Docker credential stores.
"""

from __future__ import annotations

import base64
import fcntl
import hashlib
import http.client
import os
import re
import ssl
import stat
import tempfile
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urljoin, urlparse

from ._oci_audit import (
    _LEGACY_POSTGRES_SCHEMA_INT,
    AuditedOciCandidate,
    OciAuditError,
    _parse_strict_three_part_version,
    _validate_expected_postgres_schema,
)
from ._oci_types import (
    ALLOWED_BASE_INDEX_MEDIA_TYPES,
    ALLOWED_CONFIG_MEDIA_TYPES,
    ALLOWED_INDEX_MEDIA_TYPES,
    ALLOWED_LAYER_MEDIA_TYPES,
    ALLOWED_MANIFEST_MEDIA_TYPES,
    APPROVED_BASE_IMAGE_HOSTS,
    APPROVED_BASE_IMAGE_REPO_PATH,
    DEFAULT_BASE_IMAGE_HOST,
    DEFAULT_BASE_IMAGE_NAME,
    DEFAULT_BASE_IMAGE_TAG,
    EXPECTED_DOCKERFILE_CMD,
    EXPECTED_DOCKERFILE_ENTRYPOINT,
    EXPECTED_DOCKERFILE_ENV_HOME,
    EXPECTED_DOCKERFILE_LABEL_SOURCE,
    EXPECTED_DOCKERFILE_USER,
    EXPECTED_DOCKERFILE_WORKDIR,
    EXPECTED_JAVA_MAJOR,
    EXPECTED_PLATFORM_ARCH,
    EXPECTED_PLATFORM_OS,
    EXPECTED_TEMURIN_JAVA_HOME,
    ImageDescriptorRecord,
    LockedBaseImage,
    derive_repository,
    format_image_tag,
    parse_strict_json,
    sha256_bytes,
    sha256_digest,
    split_registry_and_repo_path,
    validate_approved_base_image_reference,
    validate_approved_base_image_source,
    validate_digest,
    validate_temurin_java_25_version,
)

_WWW_AUTH_PARAM_RE = re.compile(r'([a-zA-Z_][a-zA-Z0-9_-]*)="([^"]*)"')
_APPROVED_DEFAULT_AUTH_HOSTS: dict[str, frozenset[str]] = {
    "ghcr.io": frozenset({"ghcr.io"}),
    "registry-1.docker.io": frozenset({"auth.docker.io"}),
    "index.docker.io": frozenset({"auth.docker.io"}),
}
_ACCEPT_ALL_MANIFESTS: str = ", ".join(
    sorted(ALLOWED_BASE_INDEX_MEDIA_TYPES | ALLOWED_MANIFEST_MEDIA_TYPES)
)
_FORBIDDEN_REMOTE_ANNOTATION_KEYS: frozenset[str] = frozenset({
    "vnd.docker.reference.type",
    "vnd.docker.reference.digest",
    "in-toto.io/predicate-type",
})
PRODUCTION_PUBLISH_LOCK_DIR: Path = Path("/var/lib/kodex-deploy/publish-locks")
_PRODUCTION_TRUST_ROOT_DIR: Path = Path("/etc/kodex-deploy")
_FORBIDDEN_PUBLISH_LOCK_ENV_VARS: tuple[str, ...] = (
    "KODEX_OCI_PUBLISH_LOCK_DIR",
    "KODEX_HELM_PUBLISH_LOCK_DIR",
)


class OciDistributionError(RuntimeError):
    """Raised on OCI Distribution protocol, trust, or integrity errors."""


class PublishLockError(OciDistributionError):
    """Raised when the local single-writer publish mutex for `(repository, tag)` is already held."""


class _ManifestPutConflictError(OciDistributionError):
    """Internal marker for HTTP 409/412 manifest PUT conflicts triggering immediate reconciliation."""


class TagConflictError(OciDistributionError):
    """Raised when `<version>-<buildId>` already points to a different digest."""

    def __init__(self, message: str, *, reconciliation: dict[str, Any] | None = None) -> None:
        super().__init__(message)
        self.reconciliation = reconciliation


class PublicationAmbiguousError(OciDistributionError):
    """Raised when upload outcome is unknown; caller must preserve candidate and reconcile."""

    def __init__(
        self,
        message: str,
        *,
        repository: str,
        tag: str,
        build_id: str,
        expected_digest: str,
        candidate_path: Path,
        stage: str,
        reconciliation: dict[str, Any] | None = None,
    ) -> None:
        super().__init__(message)
        self.repository = repository
        self.tag = tag
        self.build_id = build_id
        self.expected_digest = expected_digest
        self.candidate_path = candidate_path
        self.stage = stage
        self.reconciliation = reconciliation

    def to_reconciliation_record(self) -> dict[str, Any]:
        record: dict[str, Any] = {
            "status": "unknown_external_effect",
            "repository": self.repository,
            "tag": self.tag,
            "buildId": self.build_id,
            "expectedDigest": self.expected_digest,
            "candidatePath": str(self.candidate_path),
            "stage": self.stage,
            "cleanupPolicy": "preserve_candidate_until_reconciled_by_operator",
            "reason": str(self),
        }
        if self.reconciliation is not None:
            record["reconciliation"] = self.reconciliation
        return record


@dataclass(frozen=True)
class HttpResponse:
    status: int
    headers: dict[str, str]
    body: bytes


@dataclass(frozen=True)
class PublicationResult:
    repository: str
    tag: str
    version: str
    build_id: str
    digest: str
    child_digest: str
    config_digest: str
    jar_sha256: str
    reused_blobs: tuple[str, ...]
    uploaded_blobs: tuple[str, ...]
    already_published: bool
    web_release: str | None = None
    postgres_schema: str | None = None
    single_writer_lock_root: str | None = None
    single_writer_lock_path: str | None = None
    single_writer_lock_scope: str | None = None
    post_push_anonymous_readback_verified: bool = False

    def to_image_descriptor(self) -> ImageDescriptorRecord:
        return ImageDescriptorRecord(
            repository=self.repository,
            digest=self.digest,
            child_digest=self.child_digest,
            config_digest=self.config_digest,
            jar_sha256=self.jar_sha256,
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "repository": self.repository,
            "tag": self.tag,
            "version": self.version,
            "buildId": self.build_id,
            "webRelease": self.web_release,
            "postgresSchema": self.postgres_schema,
            "alreadyPublished": self.already_published,
            "reusedBlobs": list(self.reused_blobs),
            "uploadedBlobs": list(self.uploaded_blobs),
            "singleWriterLockRoot": self.single_writer_lock_root,
            "singleWriterLockPath": self.single_writer_lock_path,
            "singleWriterLockScope": self.single_writer_lock_scope,
            "postPushAnonymousReadbackVerified": self.post_push_anonymous_readback_verified,
            "registrySideImmutabilityVerifiedByClient": False,
            "immutabilityAssurance": (
                "local_fixed_single_writer_lock+post_push_anonymous_readback_only;"
                "sole_writer_identity_and_registry_immutability_require_external_evidence"
            ),
            "image": self.to_image_descriptor().to_dict(),
        }


@dataclass(frozen=True)
class ReadbackResult:
    repository: str
    tag: str
    digest: str
    child_digest: str
    config_digest: str
    layer_digests: tuple[str, ...]
    verified_layer_bytes: bool
    anonymous: bool

    def to_dict(self) -> dict[str, Any]:
        return {
            "repository": self.repository,
            "tag": self.tag,
            "digest": self.digest,
            "childDigest": self.child_digest,
            "configDigest": self.config_digest,
            "layerDigests": list(self.layer_digests),
            "verifiedLayerBytes": self.verified_layer_bytes,
            "anonymous": self.anonymous,
        }


def _origin_of(url: str) -> tuple[str, str, int]:
    parsed = urlparse(url)
    scheme = parsed.scheme.lower()
    if scheme not in ("https", "http"):
        raise OciDistributionError(f"Unsupported URL scheme {scheme!r} in {url!r}.")
    host = (parsed.hostname or "").lower()
    if not host:
        raise OciDistributionError(f"URL missing hostname: {url!r}.")
    port = parsed.port or (443 if scheme == "https" else 80)
    return scheme, host, port


def _parse_www_authenticate_bearer(header_value: str) -> dict[str, str] | None:
    stripped = header_value.strip()
    if not stripped.lower().startswith("bearer "):
        return None
    params = dict(_WWW_AUTH_PARAM_RE.findall(stripped[7:]))
    if "realm" not in params:
        return None
    return params


class _CountingSha256:
    """Streaming SHA-256 hasher that also tracks exact streamed byte length."""

    def __init__(self) -> None:
        self._hasher = hashlib.sha256()
        self.size: int = 0

    def update(self, chunk: bytes) -> None:
        self._hasher.update(chunk)
        self.size += len(chunk)

    def hexdigest(self) -> str:
        return self._hasher.hexdigest()


def _validate_strict_version_for_distribution(version: str, label: str = "version") -> tuple[int, int, int]:
    try:
        return _parse_strict_three_part_version(version, label)
    except OciAuditError as exc:
        raise OciDistributionError(str(exc)) from exc


def _check_remote_descriptor_annotations(obj: dict[str, Any], label: str) -> None:
    annotations = obj.get("annotations")
    if annotations is None:
        return
    if not isinstance(annotations, dict):
        raise OciDistributionError(f"{label} annotations must be a JSON object.")
    for key in annotations:
        if (
            key in _FORBIDDEN_REMOTE_ANNOTATION_KEYS
            or "attestation" in str(key).lower()
            or "sbom" in str(key).lower()
        ):
            raise OciDistributionError(f"{label} carries forbidden attestation/reference annotation {key!r}.")


class OciDistributionClient:
    """Zero-dependency OCI Distribution HTTP client with strict redirect & credential isolation."""

    def __init__(
        self,
        registry_host: str,
        *,
        username: str | None = None,
        password_or_token: str | None = None,
        allow_insecure_http: bool = False,
        trusted_auth_hosts: frozenset[str] | None = None,
        ca_bundle_path: Path | None = None,
        timeout_seconds: float = 60.0,
        max_redirects: int = 5,
    ) -> None:
        if not registry_host or "/" in registry_host:
            raise OciDistributionError(f"Invalid registry host: {registry_host!r}.")
        self.registry_host = registry_host.lower()
        self.scheme = "http" if allow_insecure_http else "https"
        self.allow_insecure_http = allow_insecure_http
        self.base_url = f"{self.scheme}://{self.registry_host}"
        self.registry_origin = _origin_of(self.base_url)
        self._username = username
        self._secret = password_or_token
        self._timeout = timeout_seconds
        self._max_redirects = max_redirects
        self._ssl_context = (
            None
            if allow_insecure_http
            else ssl.create_default_context(cafile=str(ca_bundle_path) if ca_bundle_path else None)
        )
        default_hosts = _APPROVED_DEFAULT_AUTH_HOSTS.get(self.registry_origin[1], frozenset({self.registry_origin[1]}))
        self._trusted_auth_hosts = trusted_auth_hosts if trusted_auth_hosts is not None else default_hosts
        self._cached_bearer_tokens: dict[tuple[str, str], str] = {}
        self._last_registry_token: str | None = None

    def _raw_http_once(
        self,
        method: str,
        url: str,
        *,
        headers: dict[str, str],
        body: bytes | None,
        stream_to_hasher: Any | None = None,
    ) -> HttpResponse:
        parsed = urlparse(url)
        scheme, host, port = _origin_of(url)
        if scheme == "http" and not self.allow_insecure_http:
            raise OciDistributionError(f"Refusing insecure HTTP connection to {url!r}.")
        target = parsed.path or "/"
        if parsed.query:
            target = f"{target}?{parsed.query}"

        conn: http.client.HTTPConnection
        if scheme == "https":
            conn = http.client.HTTPSConnection(host, port, timeout=self._timeout, context=self._ssl_context)
        else:
            conn = http.client.HTTPConnection(host, port, timeout=self._timeout)

        try:
            req_headers = dict(headers)
            if body is not None:
                req_headers["Content-Length"] = str(len(body))
            conn.request(method, target, body=body, headers=req_headers)
            resp = conn.getresponse()
            resp_headers = {k.lower(): v for k, v in resp.getheaders()}
            if stream_to_hasher is not None and 200 <= resp.status < 300:
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk:
                        break
                    stream_to_hasher.update(chunk)
                resp_body = b""
            else:
                resp_body = resp.read()
            return HttpResponse(status=resp.status, headers=resp_headers, body=resp_body)
        except OSError as exc:
            raise OciDistributionError(f"HTTP {method} {url} failed: {exc}") from exc
        finally:
            conn.close()

    def _exchange_bearer_token(self, challenge: dict[str, str], force_refresh: bool = False) -> str:
        realm = challenge["realm"]
        service = challenge.get("service", "")
        scope = challenge.get("scope", "")
        cache_key = (service, scope)
        if not force_refresh and cache_key in self._cached_bearer_tokens:
            return self._cached_bearer_tokens[cache_key]

        scheme, host, _ = _origin_of(realm)
        if scheme == "http" and not self.allow_insecure_http:
            raise OciDistributionError(f"Refusing insecure HTTP token realm: {realm!r}.")
        if host not in self._trusted_auth_hosts:
            raise OciDistributionError(
                f"Refusing to request token from untrusted auth realm host {host!r} "
                f"(trusted={sorted(self._trusted_auth_hosts)})."
            )

        query_params: list[tuple[str, str]] = []
        if service:
            query_params.append(("service", service))
        if scope:
            query_params.append(("scope", scope))
        token_url = realm
        if query_params:
            sep = "&" if "?" in realm else "?"
            token_url = f"{realm}{sep}{urlencode(query_params)}"

        token_headers: dict[str, str] = {"Accept": "application/json"}
        if self._secret is not None:
            user = self._username if self._username is not None else "token"
            encoded = base64.b64encode(f"{user}:{self._secret}".encode("utf-8")).decode("ascii")
            token_headers["Authorization"] = f"Basic {encoded}"

        resp = self._raw_http_once("GET", token_url, headers=token_headers, body=None)
        if resp.status != 200:
            raise OciDistributionError(f"Token realm {realm} returned HTTP {resp.status}.")
        token_obj = parse_strict_json(resp.body, "OCI bearer token response")
        if not isinstance(token_obj, dict):
            raise OciDistributionError("Token realm returned non-object JSON.")
        token = token_obj.get("token") or token_obj.get("access_token")
        if not isinstance(token, str) or not token:
            raise OciDistributionError("Token realm response missing token/access_token.")
        self._cached_bearer_tokens[cache_key] = token
        self._last_registry_token = token
        return token

    def request(
        self,
        method: str,
        url_or_path: str,
        *,
        headers: dict[str, str] | None = None,
        body: bytes | None = None,
        stream_to_hasher: Any | None = None,
    ) -> HttpResponse:
        """Performs a registry request with scoped Bearer auth and strict cross-origin redirect isolation."""
        current_url = urljoin(f"{self.base_url}/", url_or_path)
        base_headers = dict(headers or {})
        bearer_token: str | None = self._last_registry_token

        for auth_attempt in range(2):
            url = current_url
            req_method = method
            req_body = body
            for _redirect in range(self._max_redirects + 1):
                origin = _origin_of(url)
                send_headers = dict(base_headers)
                # Only attach Authorization to the exact approved registry origin.
                if origin == self.registry_origin and bearer_token is not None:
                    send_headers["Authorization"] = f"Bearer {bearer_token}"
                else:
                    send_headers.pop("Authorization", None)
                    send_headers.pop("Cookie", None)

                resp = self._raw_http_once(
                    req_method,
                    url,
                    headers=send_headers,
                    body=req_body,
                    stream_to_hasher=stream_to_hasher,
                )
                if resp.status == 401 and auth_attempt == 0 and origin == self.registry_origin:
                    www_auth = resp.headers.get("www-authenticate", "")
                    challenge = _parse_www_authenticate_bearer(www_auth)
                    if challenge is None:
                        return resp
                    scope_key = (challenge.get("service", ""), challenge.get("scope", ""))
                    force_refresh = bearer_token is not None and self._cached_bearer_tokens.get(scope_key) == bearer_token
                    bearer_token = self._exchange_bearer_token(challenge, force_refresh=force_refresh)
                    break

                if resp.status in (301, 302, 303, 307, 308):
                    location = resp.headers.get("location")
                    if not location:
                        raise OciDistributionError(f"HTTP {resp.status} missing Location header.")
                    next_url = urljoin(url, location)
                    next_origin = _origin_of(next_url)
                    if origin[0] == "https" and next_origin[0] != "https":
                        raise OciDistributionError(f"Refusing HTTPS->HTTP redirect to {next_url!r}.")
                    if resp.status == 303:
                        req_method = "GET"
                        req_body = None
                    url = next_url
                    continue
                return resp
            else:
                raise OciDistributionError(f"Exceeded max redirects ({self._max_redirects}) for {current_url!r}.")
        raise OciDistributionError(f"Authentication retry exhausted for {current_url!r}.")


def _extract_java_version(config_obj: dict[str, Any]) -> str:
    cfg = config_obj.get("config")
    if not isinstance(cfg, dict):
        raise OciDistributionError("Base image config.config must be a JSON object.")
    env_entries = cfg.get("Env")
    java_home: str | None = None
    java_version: str | None = None
    if isinstance(env_entries, list):
        for entry in env_entries:
            if not isinstance(entry, str):
                continue
            if entry.startswith("JAVA_HOME="):
                java_home = entry.split("=", 1)[1].strip()
            elif entry.startswith("JAVA_VERSION="):
                val = entry.split("=", 1)[1].strip()
                if val:
                    java_version = val
    if java_home != EXPECTED_TEMURIN_JAVA_HOME:
        raise OciDistributionError(
            f"Base image config JAVA_HOME={java_home!r} does not match approved Eclipse Temurin JRE "
            f"{EXPECTED_TEMURIN_JAVA_HOME!r}."
        )
    labels = cfg.get("Labels")
    if isinstance(labels, dict):
        for key in ("org.opencontainers.image.vendor", "org.opencontainers.image.url", "org.opencontainers.image.source"):
            val = labels.get(key)
            if isinstance(val, str) and val.strip():
                lower = val.strip().lower()
                if "adoptium" not in lower and "temurin" not in lower and "eclipse" not in lower:
                    raise OciDistributionError(
                        f"Base image label {key}={val!r} does not identify Eclipse Temurin / Adoptium."
                    )
        ref_name = labels.get("org.opencontainers.image.ref.name")
        if isinstance(ref_name, str) and ref_name.strip():
            lower_ref = ref_name.strip().lower()
            if "-jdk" in lower_ref and "-jre" not in lower_ref:
                raise OciDistributionError(
                    f"Base image label org.opencontainers.image.ref.name={ref_name!r} indicates JDK, not JRE."
                )
        if java_version is None:
            for key in ("org.opencontainers.image.version", "java.version"):
                val = labels.get(key)
                if isinstance(val, str) and val.strip():
                    java_version = val.strip()
                    break
    if java_version is None:
        raise OciDistributionError("Base image config does not declare JAVA_VERSION to confirm Java 25.")
    return java_version


def inspect_base_image(
    *,
    base_host: str = DEFAULT_BASE_IMAGE_HOST,
    base_repo_path: str = DEFAULT_BASE_IMAGE_NAME,
    reference: str = DEFAULT_BASE_IMAGE_TAG,
    expected_amd64_digest: str | None = None,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
) -> LockedBaseImage:
    """Resolves or verifies an approved Eclipse Temurin 25 JRE `linux/amd64` base image manifest via anonymous OCI API.

    Restricts base source strictly to approved Eclipse Temurin JRE repositories and tags/digests,
    optionally verifies an exact trusted `linux/amd64` child manifest digest, and never fabricates digests.
    """
    clean_host = base_host.strip().lower() if isinstance(base_host, str) else ""
    if clean_host not in APPROVED_BASE_IMAGE_HOSTS:
        raise OciDistributionError(
            f"Unapproved base image host {base_host!r}; approved Eclipse Temurin hosts: "
            f"{sorted(APPROVED_BASE_IMAGE_HOSTS)}."
        )
    if base_repo_path != APPROVED_BASE_IMAGE_REPO_PATH:
        raise OciDistributionError(
            f"Unapproved base image repository {base_repo_path!r}; expected {APPROVED_BASE_IMAGE_REPO_PATH!r}."
        )
    try:
        validate_approved_base_image_reference(reference)
        clean_expected_amd64 = (
            validate_digest(expected_amd64_digest, "expected_amd64_digest")
            if expected_amd64_digest is not None
            else None
        )
    except ValueError as exc:
        raise OciDistributionError(str(exc)) from exc

    query_host = "registry-1.docker.io" if clean_host == "docker.io" else clean_host
    client = OciDistributionClient(
        query_host,
        allow_insecure_http=allow_insecure_http,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )
    resp = client.request(
        "GET",
        f"/v2/{base_repo_path}/manifests/{reference}",
        headers={"Accept": _ACCEPT_ALL_MANIFESTS},
    )
    if resp.status != 200:
        raise OciDistributionError(
            f"Base image manifest fetch failed for {query_host}/{base_repo_path}:{reference} (HTTP {resp.status})."
        )
    actual_digest = sha256_digest(resp.body)
    if reference.startswith("sha256:") and actual_digest != reference:
        raise OciDistributionError(f"Base manifest digest mismatch: expected {reference}, got {actual_digest}.")

    obj = parse_strict_json(resp.body, "base image manifest")
    if not isinstance(obj, dict) or obj.get("schemaVersion") != 2:
        raise OciDistributionError("Base image manifest must have schemaVersion == 2.")

    content_type = resp.headers.get("content-type", "").split(";", 1)[0].strip()
    media_type = obj.get("mediaType") or content_type
    if media_type in ALLOWED_BASE_INDEX_MEDIA_TYPES:
        manifests = obj.get("manifests")
        if not isinstance(manifests, list):
            raise OciDistributionError("Base image index missing manifests list.")
        matches = []
        for desc in manifests:
            if not isinstance(desc, dict):
                continue
            annotations = desc.get("annotations") or {}
            if isinstance(annotations, dict) and annotations.get("vnd.docker.reference.type"):
                continue
            plat = desc.get("platform")
            if (
                isinstance(plat, dict)
                and plat.get("os") == EXPECTED_PLATFORM_OS
                and plat.get("architecture") == EXPECTED_PLATFORM_ARCH
                and not plat.get("variant")
            ):
                matches.append(desc)
        if len(matches) != 1:
            raise OciDistributionError(
                f"Expected exactly 1 linux/amd64 manifest in base index, found {len(matches)}."
            )
        platform_digest = validate_digest(matches[0].get("digest"), "base linux/amd64 digest")
        plat_resp = client.request(
            "GET",
            f"/v2/{base_repo_path}/manifests/{platform_digest}",
            headers={"Accept": ", ".join(sorted(ALLOWED_MANIFEST_MEDIA_TYPES))},
        )
        if plat_resp.status != 200:
            raise OciDistributionError(f"Base platform manifest fetch failed (HTTP {plat_resp.status}).")
        if sha256_digest(plat_resp.body) != platform_digest:
            raise OciDistributionError("Base platform manifest digest verification failed.")
        manifest_digest = platform_digest
        manifest_obj = parse_strict_json(plat_resp.body, "base platform manifest")
    elif media_type in ALLOWED_MANIFEST_MEDIA_TYPES:
        manifest_digest = actual_digest
        manifest_obj = obj
    else:
        raise OciDistributionError(f"Unsupported base image mediaType: {media_type!r}.")

    if clean_expected_amd64 is not None and manifest_digest != clean_expected_amd64:
        raise OciDistributionError(
            f"Resolved Temurin linux/amd64 child manifest digest {manifest_digest} "
            f"!= trusted expected_amd64_digest {clean_expected_amd64}."
        )

    config_desc = manifest_obj.get("config")
    if not isinstance(config_desc, dict):
        raise OciDistributionError("Base platform manifest missing config descriptor.")
    config_digest = validate_digest(config_desc.get("digest"), "base config digest")
    layers_raw = manifest_obj.get("layers")
    if not isinstance(layers_raw, list) or not layers_raw:
        raise OciDistributionError("Base platform manifest missing layers.")
    layer_digests = tuple(validate_digest(item.get("digest"), f"base.layers[{i}]") for i, item in enumerate(layers_raw))

    cfg_resp = client.request("GET", f"/v2/{base_repo_path}/blobs/{config_digest}")
    if cfg_resp.status != 200:
        raise OciDistributionError(f"Base config blob fetch failed (HTTP {cfg_resp.status}).")
    if sha256_digest(cfg_resp.body) != config_digest:
        raise OciDistributionError("Base config blob SHA-256 verification failed.")
    config_obj = parse_strict_json(cfg_resp.body, "base image config")
    if not isinstance(config_obj, dict):
        raise OciDistributionError("Base image config must be a JSON object.")
    if config_obj.get("os") != EXPECTED_PLATFORM_OS or config_obj.get("architecture") != EXPECTED_PLATFORM_ARCH:
        raise OciDistributionError(
            f"Base config platform mismatch: os={config_obj.get('os')!r}, arch={config_obj.get('architecture')!r}."
        )
    rootfs = config_obj.get("rootfs")
    if not isinstance(rootfs, dict) or rootfs.get("type") != "layers":
        raise OciDistributionError("Base config rootfs.type must be 'layers'.")
    diff_ids_raw = rootfs.get("diff_ids")
    if not isinstance(diff_ids_raw, list) or len(diff_ids_raw) != len(layer_digests):
        raise OciDistributionError("Base config diff_ids count mismatch.")
    diff_ids = tuple(validate_digest(d, f"base.diff_ids[{i}]") for i, d in enumerate(diff_ids_raw))
    history = config_obj.get("history")
    history_count = len(history) if isinstance(history, list) else 0
    java_version = _extract_java_version(config_obj)
    try:
        validate_temurin_java_25_version(java_version, "Base image JAVA_VERSION")
    except ValueError as exc:
        raise OciDistributionError(str(exc)) from exc

    canonical_host = "docker.io"
    canonical_repo = f"{canonical_host}/{base_repo_path}"
    try:
        validate_approved_base_image_source(canonical_repo)
    except ValueError as exc:
        raise OciDistributionError(str(exc)) from exc
    pinned_ref = f"{canonical_repo}@{manifest_digest}"
    return LockedBaseImage(
        reference=pinned_ref,
        manifest_digest=manifest_digest,
        config_digest=config_digest,
        layer_digests=layer_digests,
        diff_ids=diff_ids,
        history_count=history_count,
        java_version=java_version,
    )


def _check_existing_tag_digest(client: OciDistributionClient, repo_path: str, tag: str) -> str | None:
    resp = client.request(
        "HEAD",
        f"/v2/{repo_path}/manifests/{tag}",
        headers={"Accept": _ACCEPT_ALL_MANIFESTS},
    )
    if resp.status == 404:
        return None
    if resp.status == 200:
        header_digest = resp.headers.get("docker-content-digest")
        if header_digest:
            return validate_digest(header_digest, "existing tag Docker-Content-Digest")
        get_resp = client.request(
            "GET",
            f"/v2/{repo_path}/manifests/{tag}",
            headers={"Accept": _ACCEPT_ALL_MANIFESTS},
        )
        if get_resp.status == 404:
            return None
        if get_resp.status == 200:
            return sha256_digest(get_resp.body)
        raise OciDistributionError(f"GET existing tag {tag} returned HTTP {get_resp.status}.")
    raise OciDistributionError(f"HEAD existing tag {tag} returned HTTP {resp.status}.")


def _upload_blob_exact(
    client: OciDistributionClient,
    repo_path: str,
    digest: str,
    raw_bytes: bytes,
) -> bool:
    """Returns True if uploaded, False if already present and reused via HEAD."""
    head_resp = client.request("HEAD", f"/v2/{repo_path}/blobs/{digest}")
    if head_resp.status == 200:
        header_digest = head_resp.headers.get("docker-content-digest")
        if header_digest and header_digest != digest:
            raise OciDistributionError(
                f"Registry HEAD blob {digest} returned conflicting Docker-Content-Digest {header_digest}."
            )
        return False
    if head_resp.status != 404:
        raise OciDistributionError(f"HEAD blob {digest} returned unexpected HTTP {head_resp.status}.")

    start_resp = client.request("POST", f"/v2/{repo_path}/blobs/uploads/", body=b"")
    if start_resp.status != 202:
        raise OciDistributionError(f"POST blob upload session for {digest} returned HTTP {start_resp.status}.")
    location = start_resp.headers.get("location")
    if not location:
        raise OciDistributionError(f"Blob upload session for {digest} missing Location header.")

    sep = "&" if "?" in location else "?"
    put_url = f"{location}{sep}{urlencode({'digest': digest})}"
    put_resp = client.request(
        "PUT",
        put_url,
        headers={"Content-Type": "application/octet-stream"},
        body=raw_bytes,
    )
    if put_resp.status != 201:
        raise OciDistributionError(f"PUT blob {digest} returned HTTP {put_resp.status}.")
    confirmed = put_resp.headers.get("docker-content-digest")
    if confirmed and confirmed != digest:
        raise OciDistributionError(
            f"PUT blob {digest} confirmed mismatched Docker-Content-Digest {confirmed}."
        )
    return True


def _put_manifest_exact(
    client: OciDistributionClient,
    repo_path: str,
    reference: str,
    media_type: str,
    raw_bytes: bytes,
    expected_digest: str,
) -> None:
    if sha256_digest(raw_bytes) != expected_digest:
        raise OciDistributionError("Internal error: manifest bytes do not match expected_digest before PUT.")
    resp = client.request(
        "PUT",
        f"/v2/{repo_path}/manifests/{reference}",
        headers={"Content-Type": media_type},
        body=raw_bytes,
    )
    if resp.status in (409, 412):
        raise _ManifestPutConflictError(
            f"PUT manifest {reference} rejected with conflict HTTP {resp.status}."
        )
    if resp.status not in (200, 201):
        raise OciDistributionError(f"PUT manifest {reference} returned HTTP {resp.status}.")
    confirmed = resp.headers.get("docker-content-digest")
    if confirmed and confirmed != expected_digest:
        raise OciDistributionError(
            f"PUT manifest {reference} confirmed mismatched digest {confirmed} != {expected_digest}."
        )


def _is_same_or_inside_path(candidate: Path, root: Path) -> bool:
    try:
        candidate.resolve(strict=False).relative_to(root.resolve(strict=False))
        return True
    except ValueError:
        return False


class _OciPublishLock:
    """Host-level single-writer exclusive `flock` mutex keyed by `(repository, tag)` (P2-2).

    - `mode == "production"`: strictly binds the fixed externally pre-provisioned single host lock
      root `PRODUCTION_PUBLISH_LOCK_DIR` (`/var/lib/kodex-deploy/publish-locks`, non-symlink,
      mode `0700`, owned by the sole authorized publisher UID). Rejects caller `lock_dir` overrides,
      environment variable overrides, and `/tmp` fallback.
    - `mode == "rehearsal"`: requires an explicit isolated `lock_dir` outside production roots
      and never falls back to ambient `/tmp` or environment variables.
    - Explicitly a local single-writer barrier (NOT a substitute for external proof of sole
      authorized registry writer identity or registry-side immutable-tag enforcement).
    """

    def __init__(
        self,
        repository: str,
        tag: str,
        *,
        mode: str,
        lock_dir: Path | None = None,
    ) -> None:
        self.repository = repository
        self.tag = tag
        self.mode = mode
        if mode == "production":
            if lock_dir is not None:
                raise PublishLockError(
                    f"production mode forbids overriding the fixed externally pre-provisioned single-writer "
                    f"lock root {PRODUCTION_PUBLISH_LOCK_DIR} via publish_lock_dir ({lock_dir})."
                )
            for env_key in _FORBIDDEN_PUBLISH_LOCK_ENV_VARS:
                if os.environ.get(env_key, "").strip():
                    raise PublishLockError(
                        f"production mode forbids overriding {PRODUCTION_PUBLISH_LOCK_DIR} via environment "
                        f"variable {env_key}."
                    )
            self._lock_dir = PRODUCTION_PUBLISH_LOCK_DIR
            self.lock_scope = "fixed_production_host_lock_root"
        elif mode == "rehearsal":
            if lock_dir is None:
                raise PublishLockError(
                    "rehearsal mode requires an explicit isolated publish_lock_dir "
                    "(ambient /tmp and environment-variable fallbacks are forbidden)."
                )
            if not lock_dir.is_absolute():
                raise PublishLockError(
                    f"rehearsal publish_lock_dir must be an absolute path, got {lock_dir}."
                )
            if _is_same_or_inside_path(lock_dir, PRODUCTION_PUBLISH_LOCK_DIR) or _is_same_or_inside_path(
                lock_dir, _PRODUCTION_TRUST_ROOT_DIR
            ):
                raise PublishLockError(
                    f"rehearsal publish_lock_dir {lock_dir} must not overlap production roots."
                )
            if lock_dir.resolve(strict=False) == Path(tempfile.gettempdir()).resolve(strict=False):
                raise PublishLockError(
                    f"rehearsal publish_lock_dir must be a dedicated isolated directory, never shared {lock_dir}."
                )
            self._lock_dir = lock_dir
            self.lock_scope = "rehearsal_isolated_host_lock_root"
        else:
            raise PublishLockError(f"Unsupported mode for publish lock: {mode!r}.")

        key_hex = sha256_bytes(f"{repository}:{tag}".encode("utf-8"))[:32]
        self.lock_path = self._lock_dir / f"oci-image-{key_hex}.lock"
        self._fd: int | None = None

    @property
    def lock_root(self) -> Path:
        return self._lock_dir

    def acquire(self) -> tuple[Path, Path, str]:
        if self._lock_dir.is_symlink():
            raise PublishLockError(f"Refusing symlink publish lock directory: {self._lock_dir}")
        if self.mode == "production":
            if not self._lock_dir.exists():
                raise PublishLockError(
                    f"Fixed production publish lock root {self._lock_dir} does not exist; "
                    "host-admin must pre-provision it as a non-symlink 0700 directory owned by the sole publisher."
                )
            for tmp_root in (Path(tempfile.gettempdir()), Path("/tmp"), Path("/var/tmp")):
                if _is_same_or_inside_path(self._lock_dir, tmp_root):
                    raise PublishLockError(
                        f"production publish lock root {self._lock_dir} must not reside under temporary directory {tmp_root}."
                    )
        else:
            self._lock_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
            os.chmod(self._lock_dir, 0o700)

        dir_st = os.lstat(self._lock_dir)
        if (
            stat.S_ISLNK(dir_st.st_mode)
            or not stat.S_ISDIR(dir_st.st_mode)
            or dir_st.st_uid != os.geteuid()
            or stat.S_IMODE(dir_st.st_mode) != 0o700
        ):
            raise PublishLockError(
                f"Publish lock directory {self._lock_dir} must be a non-symlink directory owned by UID "
                f"{os.geteuid()} with exact mode 0700."
            )
        if self.lock_path.is_symlink():
            raise PublishLockError(f"Refusing symlink publish lock file: {self.lock_path}")
        no_follow = getattr(os, "O_NOFOLLOW", 0)
        cloexec = getattr(os, "O_CLOEXEC", 0)
        fd = os.open(str(self.lock_path), os.O_RDWR | os.O_CREAT | no_follow | cloexec, 0o600)
        try:
            dir_st_after = os.lstat(self._lock_dir)
            if (dir_st_after.st_dev, dir_st_after.st_ino) != (dir_st.st_dev, dir_st.st_ino):
                raise PublishLockError(
                    f"Publish lock directory {self._lock_dir} changed identity during lock open."
                )
            st = os.fstat(fd)
            if not stat.S_ISREG(st.st_mode) or st.st_uid != os.geteuid():
                raise PublishLockError(f"Publish lock file {self.lock_path} failed regular-file/owner check.")
            os.fchmod(fd, 0o600)
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as exc:
                raise PublishLockError(
                    f"Concurrent local OCI publication rejected: single-writer lock already held for "
                    f"{self.repository}:{self.tag} ({self.lock_path})."
                ) from exc
            os.ftruncate(fd, 0)
            os.write(
                fd,
                f"pid={os.getpid()} mode={self.mode} ref={self.repository}:{self.tag}\n".encode("utf-8"),
            )
            os.fsync(fd)
            self._fd = fd
            return self._lock_dir, self.lock_path, self.lock_scope
        except BaseException:
            os.close(fd)
            raise

    def release(self) -> None:
        if self._fd is not None:
            try:
                fcntl.flock(self._fd, fcntl.LOCK_UN)
            finally:
                os.close(self._fd)
                self._fd = None

    def __enter__(self) -> tuple[Path, Path, str]:
        return self.acquire()

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.release()


def _verify_publish_version_and_schema_source(
    *,
    kodex_repo_root: Path,
    candidate: AuditedOciCandidate,
    mode: str,
    clean_expected_schema: str | int,
    legacy_33_whitelist: Sequence[Any] | None,
    legacy_33_purpose: str | None,
    product_commit: str | None,
    build_kodex_commit: str | None,
) -> None:
    """Enforces unified V (`Kodex/version.txt`), sparse D chain (`to-*/edge.sql`), and signed PG33 whitelist."""
    if not isinstance(kodex_repo_root, Path) or kodex_repo_root.is_symlink() or not kodex_repo_root.is_dir():
        raise OciDistributionError(
            f"kodex_repo_root must be an existing non-symlink directory to verify V and sparse D: {kodex_repo_root!r}"
        )
    if __package__ in (None, ""):
        from release.manifest import (
            ALLOWED_LEGACY_33_PURPOSES,
            ReleaseManifestError,
            read_kodex_version_file,
            resolve_postgres_schema_chain,
        )
    else:
        from .manifest import (
            ALLOWED_LEGACY_33_PURPOSES,
            ReleaseManifestError,
            read_kodex_version_file,
            resolve_postgres_schema_chain,
        )

    try:
        repo_version, _ = read_kodex_version_file(kodex_repo_root / "version.txt")
    except ReleaseManifestError as exc:
        raise OciDistributionError(f"Failed to read Kodex/version.txt: {exc}") from exc
    if repo_version != candidate.version:
        raise OciDistributionError(
            f"candidate.version={candidate.version!r} does not match Kodex/version.txt={repo_version!r}."
        )

    if type(clean_expected_schema) is str:
        try:
            chain = resolve_postgres_schema_chain(
                kodex_repo_root,
                expected_application_version=candidate.version,
            )
        except ReleaseManifestError as exc:
            raise OciDistributionError(f"Failed to resolve structural schema chain: {exc}") from exc
        if chain.postgres_schema != clean_expected_schema:
            raise OciDistributionError(
                f"expected_postgres_schema={clean_expected_schema!r} does not match structural edge chain "
                f"terminal D={chain.postgres_schema!r}."
            )
        return

    # Legacy integer 33 path: must not contradict canonical `to-*` edge dirs and must match signed whitelist.
    maintenance_dir = kodex_repo_root / "scripts" / "maintenance"
    if maintenance_dir.is_dir() and not maintenance_dir.is_symlink():
        to_entries = sorted(p.name for p in maintenance_dir.iterdir() if p.name.startswith("to-"))
        if to_entries:
            raise OciDistributionError(
                f"Legacy-33 publication contradicts canonical structural edge directories {to_entries} in source."
            )
    if not legacy_33_whitelist:
        raise OciDistributionError(
            "Legacy integer postgresSchema=33 publication requires a verified signed legacy_33_whitelist."
        )
    if not legacy_33_purpose or legacy_33_purpose not in ALLOWED_LEGACY_33_PURPOSES:
        raise OciDistributionError(
            f"Legacy integer postgresSchema=33 publication requires explicit legacy_33_purpose in "
            f"{sorted(ALLOWED_LEGACY_33_PURPOSES)}, got {legacy_33_purpose!r}."
        )
    if not product_commit or not build_kodex_commit:
        raise OciDistributionError(
            "Legacy integer postgresSchema=33 publication requires explicit product_commit and build_kodex_commit."
        )
    if not any(
        entry.matches_role_asset(
            mode=mode,
            purpose=legacy_33_purpose,
            role=candidate.role,
            version=candidate.version,
            product_commit=product_commit,
            build_kodex_commit=build_kodex_commit,
            jar_sha256=candidate.jar_sha256,
        )
        for entry in legacy_33_whitelist
    ):
        raise OciDistributionError(
            f"Legacy integer postgresSchema=33 publication rejected: no signed legacy-33 whitelist entry matches "
            f"(mode={mode!r}, purpose={legacy_33_purpose!r}, role={candidate.role!r}, version={candidate.version!r}, "
            f"commits, jarSha256={candidate.jar_sha256})."
        )


def _reconcile_on_write_error(
    *,
    registry: str,
    role: str,
    mode: str,
    version: str,
    build_id: str,
    expected_digest: str,
    username: str | None,
    password_or_token: str | None,
    allow_insecure_http: bool,
    trusted_auth_hosts: frozenset[str] | None,
    ca_bundle_path: Path | None,
) -> dict[str, Any]:
    """Performs original-coordinate read-only reconciliation (preferring zero-credential anonymous read)."""
    try:
        rec = reconcile_publication(
            registry=registry,
            role=role,
            mode=mode,
            version=version,
            build_id=build_id,
            expected_digest=expected_digest,
            username=None,
            password_or_token=None,
            allow_insecure_http=allow_insecure_http,
            trusted_auth_hosts=trusted_auth_hosts,
            ca_bundle_path=ca_bundle_path,
        )
        rec["anonymousReconciled"] = True
        return rec
    except OciDistributionError as anon_exc:
        if username is None and password_or_token is None:
            return {
                "outcome": "reconciliation_failed",
                "anonymousReconciled": False,
                "error": str(anon_exc),
            }
        try:
            rec = reconcile_publication(
                registry=registry,
                role=role,
                mode=mode,
                version=version,
                build_id=build_id,
                expected_digest=expected_digest,
                username=username,
                password_or_token=password_or_token,
                allow_insecure_http=allow_insecure_http,
                trusted_auth_hosts=trusted_auth_hosts,
                ca_bundle_path=ca_bundle_path,
            )
            rec["anonymousReconciled"] = False
            rec["anonymousError"] = str(anon_exc)
            return rec
        except OciDistributionError as auth_exc:
            return {
                "outcome": "reconciliation_failed",
                "anonymousReconciled": False,
                "anonymousError": str(anon_exc),
                "error": str(auth_exc),
            }


def publish_oci_candidate(
    *,
    candidate: AuditedOciCandidate,
    registry: str,
    mode: str,
    build_id: str,
    kodex_repo_root: Path,
    expected_postgres_schema: str | int,
    expected_base_digest: str,
    username: str | None = None,
    password_or_token: str | None = None,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
    legacy_33_whitelist: Sequence[Any] | None = None,
    legacy_33_purpose: str | None = None,
    product_commit: str | None = None,
    build_kodex_commit: str | None = None,
    publish_lock_dir: Path | None = None,
    verify_anonymous_readback_after_push: bool = True,
) -> PublicationResult:
    """Publishes an already-audited OCI candidate verbatim via OCI Distribution HTTP API.

    Security & concurrency invariants (P1-1, P2-1, P2-2):
    - Requires explicit `kodex_repo_root` (`Kodex/version.txt` == V and sparse `to-*/edge.sql` == D,
      or signed PG33 whitelist + purpose + commits + JAR SHA-256), non-null `expected_postgres_schema`,
      and approved Temurin 25 JRE `expected_base_digest`.
    - Acquires an exclusive host single-writer `flock` mutex for `(repository, tag)` under fixed
      externally pre-provisioned `PRODUCTION_PUBLISH_LOCK_DIR` in production (forbidding CLI/env/tmp
      overrides) or explicit isolated `publish_lock_dir` in rehearsal, spanning pre-check, uploads,
      manifest PUT, and post-push anonymous read-back.
    - Never accepts caller-asserted registry immutability flags; honestly reports local single-writer
      lock + post-push anonymous read-back (`registrySideImmutabilityVerifiedByClient=False`) while
      requiring independent external evidence for sole registry writer identity or registry immutability.
    - On HTTP 409/412 conflict or any lost-response/transport/5xx error during mutation, immediately
      reconciles original coordinates via zero-credential anonymous read-only lookup; raises
      `TagConflictError` if a foreign digest owns the tag, or `PublicationAmbiguousError` with the
      reconciliation record without swallowing or blindly overwriting.
    """
    _validate_strict_version_for_distribution(candidate.version, "candidate.version")
    try:
        clean_expected_schema = _validate_expected_postgres_schema(
            expected_postgres_schema,
            candidate.version,
            "expected_postgres_schema",
        )
        assert clean_expected_schema is not None
        candidate.base_image.verify_trusted_amd64_digest(expected_base_digest)
    except (OciAuditError, ValueError) as exc:
        raise OciDistributionError(str(exc)) from exc

    _verify_publish_version_and_schema_source(
        kodex_repo_root=kodex_repo_root,
        candidate=candidate,
        mode=mode,
        clean_expected_schema=clean_expected_schema,
        legacy_33_whitelist=legacy_33_whitelist,
        legacy_33_purpose=legacy_33_purpose,
        product_commit=product_commit,
        build_kodex_commit=build_kodex_commit,
    )

    if type(clean_expected_schema) is str:
        if candidate.postgres_schema != clean_expected_schema:
            raise OciDistributionError(
                f"Audited {candidate.role} candidate postgres_schema={candidate.postgres_schema!r} "
                f"!= expected {clean_expected_schema!r} (refusing to publish without verified kodex-postgres-version.txt)."
            )
    elif clean_expected_schema == _LEGACY_POSTGRES_SCHEMA_INT:
        if candidate.postgres_schema is not None:
            raise OciDistributionError(
                f"Legacy-33 {candidate.role} candidate unexpectedly carries canonical DBXYZ postgres_schema="
                f"{candidate.postgres_schema!r}."
            )

    repository = derive_repository(registry, candidate.role, mode)
    tag = format_image_tag(candidate.version, build_id)
    if mode == "production" and allow_insecure_http:
        raise OciDistributionError("production mode forbids allow_insecure_http=True.")
    host, repo_path = split_registry_and_repo_path(repository)

    with _OciPublishLock(repository, tag, mode=mode, lock_dir=publish_lock_dir) as (
        lock_root,
        lock_path,
        lock_scope,
    ):
        client = OciDistributionClient(
            host,
            username=username,
            password_or_token=password_or_token,
            allow_insecure_http=allow_insecure_http,
            trusted_auth_hosts=trusted_auth_hosts,
            ca_bundle_path=ca_bundle_path,
        )

        # Pre-check is an advisory duplicate/conflict screen under local single-writer lock only;
        # registry-side immutability and post-push anonymous readback remain separate guarantees.
        existing_digest = _check_existing_tag_digest(client, repo_path, tag)
        if existing_digest is not None:
            if existing_digest == candidate.top_digest:
                post_verified = False
                if verify_anonymous_readback_after_push:
                    verify_remote_readback(
                        registry=registry,
                        role=candidate.role,
                        mode=mode,
                        version=candidate.version,
                        build_id=build_id,
                        expected_digest=candidate.top_digest,
                        expected_child_digest=candidate.child_digest,
                        expected_config_digest=candidate.config_digest,
                        verify_layer_bytes=False,
                        allow_insecure_http=allow_insecure_http,
                        trusted_auth_hosts=trusted_auth_hosts,
                        ca_bundle_path=ca_bundle_path,
                    )
                    post_verified = True
                return PublicationResult(
                    repository=repository,
                    tag=tag,
                    version=candidate.version,
                    build_id=build_id,
                    digest=candidate.top_digest,
                    child_digest=candidate.child_digest,
                    config_digest=candidate.config_digest,
                    jar_sha256=candidate.jar_sha256,
                    reused_blobs=tuple(b.digest for b in candidate.blobs_to_upload),
                    uploaded_blobs=(),
                    already_published=True,
                    web_release=candidate.web_release,
                    postgres_schema=candidate.postgres_schema,
                    single_writer_lock_root=str(lock_root),
                    single_writer_lock_path=str(lock_path),
                    single_writer_lock_scope=lock_scope,
                    post_push_anonymous_readback_verified=post_verified,
                )
            raise TagConflictError(
                f"Refusing to overwrite immutable tag {repository}:{tag}: "
                f"remote digest {existing_digest} != audited candidate {candidate.top_digest}.",
                reconciliation={
                    "repository": repository,
                    "tag": tag,
                    "buildId": build_id,
                    "expectedDigest": candidate.top_digest,
                    "observedTagDigest": existing_digest,
                    "outcome": "foreign_tag_conflict",
                },
            )

        reused: list[str] = []
        uploaded: list[str] = []
        seen_blob_digests: set[str] = set()
        stage = "blob_upload"
        try:
            for blob in candidate.blobs_to_upload:
                if blob.digest in seen_blob_digests:
                    continue
                seen_blob_digests.add(blob.digest)
                was_uploaded = _upload_blob_exact(client, repo_path, blob.digest, blob.raw_bytes)
                if was_uploaded:
                    uploaded.append(blob.digest)
                else:
                    reused.append(blob.digest)

            if candidate.top_is_index:
                stage = "put_child_manifest"
                _put_manifest_exact(
                    client,
                    repo_path,
                    candidate.child_digest,
                    candidate.child_media_type,
                    candidate.child_raw_bytes,
                    candidate.child_digest,
                )

            stage = "put_top_manifest_by_tag"
            _put_manifest_exact(
                client,
                repo_path,
                tag,
                candidate.top_media_type,
                candidate.top_raw_bytes,
                candidate.top_digest,
            )
        except OciDistributionError as exc:
            rec = _reconcile_on_write_error(
                registry=registry,
                role=candidate.role,
                mode=mode,
                version=candidate.version,
                build_id=build_id,
                expected_digest=candidate.top_digest,
                username=username,
                password_or_token=password_or_token,
                allow_insecure_http=allow_insecure_http,
                trusted_auth_hosts=trusted_auth_hosts,
                ca_bundle_path=ca_bundle_path,
            )
            if rec.get("outcome") == "foreign_tag_conflict":
                raise TagConflictError(
                    f"Concurrent tag conflict detected on {repository}:{tag} during {stage}: "
                    f"remote digest {rec.get('observedTagDigest')} != expected {candidate.top_digest}.",
                    reconciliation=rec,
                ) from exc
            raise PublicationAmbiguousError(
                f"Publication interrupted during {stage}: {exc}",
                repository=repository,
                tag=tag,
                build_id=build_id,
                expected_digest=candidate.top_digest,
                candidate_path=candidate.candidate_path,
                stage=stage,
                reconciliation=rec,
            ) from exc

        post_verified = False
        if verify_anonymous_readback_after_push:
            stage = "post_push_anonymous_readback"
            try:
                verify_remote_readback(
                    registry=registry,
                    role=candidate.role,
                    mode=mode,
                    version=candidate.version,
                    build_id=build_id,
                    expected_digest=candidate.top_digest,
                    expected_child_digest=candidate.child_digest,
                    expected_config_digest=candidate.config_digest,
                    verify_layer_bytes=False,
                    allow_insecure_http=allow_insecure_http,
                    trusted_auth_hosts=trusted_auth_hosts,
                    ca_bundle_path=ca_bundle_path,
                )
                post_verified = True
            except OciDistributionError as exc:
                rec = _reconcile_on_write_error(
                    registry=registry,
                    role=candidate.role,
                    mode=mode,
                    version=candidate.version,
                    build_id=build_id,
                    expected_digest=candidate.top_digest,
                    username=username,
                    password_or_token=password_or_token,
                    allow_insecure_http=allow_insecure_http,
                    trusted_auth_hosts=trusted_auth_hosts,
                    ca_bundle_path=ca_bundle_path,
                )
                if rec.get("outcome") == "foreign_tag_conflict":
                    raise TagConflictError(
                        f"Post-push readback detected foreign overwrite on {repository}:{tag}: "
                        f"remote digest {rec.get('observedTagDigest')} != expected {candidate.top_digest}.",
                        reconciliation=rec,
                    ) from exc
                raise PublicationAmbiguousError(
                    f"Post-push anonymous readback failed during {stage}: {exc}",
                    repository=repository,
                    tag=tag,
                    build_id=build_id,
                    expected_digest=candidate.top_digest,
                    candidate_path=candidate.candidate_path,
                    stage=stage,
                    reconciliation=rec,
                ) from exc

        return PublicationResult(
            repository=repository,
            tag=tag,
            version=candidate.version,
            build_id=build_id,
            digest=candidate.top_digest,
            child_digest=candidate.child_digest,
            config_digest=candidate.config_digest,
            jar_sha256=candidate.jar_sha256,
            reused_blobs=tuple(reused),
            uploaded_blobs=tuple(uploaded),
            already_published=False,
            web_release=candidate.web_release,
            postgres_schema=candidate.postgres_schema,
            single_writer_lock_root=str(lock_root),
            single_writer_lock_path=str(lock_path),
            single_writer_lock_scope=lock_scope,
            post_push_anonymous_readback_verified=post_verified,
        )


def reconcile_publication(
    *,
    registry: str,
    role: str,
    mode: str,
    version: str,
    build_id: str,
    expected_digest: str,
    username: str | None = None,
    password_or_token: str | None = None,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
) -> dict[str, Any]:
    """Read-only reconciliation for an interrupted upload by original buildId and expected digest."""
    _validate_strict_version_for_distribution(version, "version")
    repository = derive_repository(registry, role, mode)
    tag = format_image_tag(version, build_id)
    validate_digest(expected_digest, "expected_digest")
    if mode == "production" and allow_insecure_http:
        raise OciDistributionError("production mode forbids allow_insecure_http=True.")
    host, repo_path = split_registry_and_repo_path(repository)

    client = OciDistributionClient(
        host,
        username=username,
        password_or_token=password_or_token,
        allow_insecure_http=allow_insecure_http,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )
    tag_digest = _check_existing_tag_digest(client, repo_path, tag)
    by_digest_resp = client.request(
        "HEAD",
        f"/v2/{repo_path}/manifests/{expected_digest}",
        headers={"Accept": _ACCEPT_ALL_MANIFESTS},
    )
    digest_present = by_digest_resp.status == 200
    if digest_present:
        by_digest_hdr = by_digest_resp.headers.get("docker-content-digest")
        if by_digest_hdr and by_digest_hdr != expected_digest:
            raise OciDistributionError(
                f"HEAD manifest {expected_digest} confirmed mismatched Docker-Content-Digest {by_digest_hdr}."
            )
    if tag_digest is None:
        outcome = "tag_absent_digest_present" if digest_present else "absent"
    elif tag_digest == expected_digest:
        outcome = "matched"
    else:
        outcome = "foreign_tag_conflict"

    return {
        "repository": repository,
        "tag": tag,
        "buildId": build_id,
        "expectedDigest": expected_digest,
        "observedTagDigest": tag_digest,
        "expectedDigestPresent": digest_present,
        "anonymous": username is None and password_or_token is None,
        "outcome": outcome,
    }


def verify_remote_readback(
    *,
    registry: str,
    role: str,
    mode: str,
    version: str,
    build_id: str,
    expected_digest: str,
    expected_child_digest: str | None = None,
    expected_config_digest: str | None = None,
    verify_layer_bytes: bool = True,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
) -> ReadbackResult:
    """Performs a zero-credential anonymous read-back of published manifest, child, config, and layers.

    Binds immutable OCI manifest/child/config/layer identity only; never infers `postgresSchema` (D)
    from image tags.
    """
    _validate_strict_version_for_distribution(version, "version")
    repository = derive_repository(registry, role, mode)
    tag = format_image_tag(version, build_id)
    validate_digest(expected_digest, "expected_digest")
    if expected_child_digest is not None:
        validate_digest(expected_child_digest, "expected_child_digest")
    if expected_config_digest is not None:
        validate_digest(expected_config_digest, "expected_config_digest")
    if mode == "production" and allow_insecure_http:
        raise OciDistributionError("production mode forbids allow_insecure_http=True.")

    host, repo_path = split_registry_and_repo_path(repository)
    # Explicitly construct a zero-credential client; never reads ambient Docker auth.
    client = OciDistributionClient(
        host,
        username=None,
        password_or_token=None,
        allow_insecure_http=allow_insecure_http,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )

    tag_resp = client.request(
        "GET",
        f"/v2/{repo_path}/manifests/{tag}",
        headers={"Accept": _ACCEPT_ALL_MANIFESTS},
    )
    if tag_resp.status != 200:
        raise OciDistributionError(f"Anonymous read-back of {repository}:{tag} failed (HTTP {tag_resp.status}).")
    actual_top_digest = sha256_digest(tag_resp.body)
    if actual_top_digest != expected_digest:
        raise OciDistributionError(
            f"Anonymous read-back tag {tag} digest mismatch: expected {expected_digest}, got {actual_top_digest}."
        )
    header_digest = tag_resp.headers.get("docker-content-digest")
    if header_digest and header_digest != expected_digest:
        raise OciDistributionError(
            f"Anonymous read-back Docker-Content-Digest mismatch: {header_digest} != {expected_digest}."
        )

    top_obj = parse_strict_json(tag_resp.body, "remote top manifest")
    if not isinstance(top_obj, dict) or top_obj.get("schemaVersion") != 2:
        raise OciDistributionError("Remote top artifact must have schemaVersion == 2.")
    if "subject" in top_obj or "artifactType" in top_obj:
        raise OciDistributionError("Remote top artifact must not carry subject or artifactType.")
    _check_remote_descriptor_annotations(top_obj, "remote top artifact")
    content_type = tag_resp.headers.get("content-type", "").split(";", 1)[0].strip()
    top_mt = top_obj.get("mediaType") or content_type

    if top_mt in ALLOWED_INDEX_MEDIA_TYPES:
        manifests = top_obj.get("manifests")
        if not isinstance(manifests, list) or len(manifests) != 1:
            raise OciDistributionError("Remote OCI index must contain exactly 1 runnable manifest.")
        child_desc = manifests[0]
        if not isinstance(child_desc, dict):
            raise OciDistributionError("Remote OCI index child descriptor must be a JSON object.")
        _check_remote_descriptor_annotations(child_desc, "remote index child descriptor")
        child_desc_mt = child_desc.get("mediaType")
        if child_desc_mt not in ALLOWED_MANIFEST_MEDIA_TYPES:
            raise OciDistributionError(f"Remote child descriptor mediaType {child_desc_mt!r} is not whitelisted.")
        child_platform = child_desc.get("platform")
        if isinstance(child_platform, dict):
            if (
                child_platform.get("os") != EXPECTED_PLATFORM_OS
                or child_platform.get("architecture") != EXPECTED_PLATFORM_ARCH
                or child_platform.get("variant")
            ):
                raise OciDistributionError(f"Remote child descriptor platform mismatch: {child_platform!r}.")
        child_digest = validate_digest(child_desc.get("digest"), "remote child digest")
        child_resp = client.request(
            "GET",
            f"/v2/{repo_path}/manifests/{child_digest}",
            headers={"Accept": ", ".join(sorted(ALLOWED_MANIFEST_MEDIA_TYPES))},
        )
        if child_resp.status != 200:
            raise OciDistributionError(f"Anonymous read-back of child manifest failed (HTTP {child_resp.status}).")
        if sha256_digest(child_resp.body) != child_digest:
            raise OciDistributionError("Remote child manifest SHA-256 mismatch.")
        manifest_obj = parse_strict_json(child_resp.body, "remote child manifest")
        if not isinstance(manifest_obj, dict) or manifest_obj.get("schemaVersion") != 2:
            raise OciDistributionError("Remote child manifest must have schemaVersion == 2.")
        if "subject" in manifest_obj or "artifactType" in manifest_obj:
            raise OciDistributionError("Remote child manifest must not carry subject or artifactType.")
        _check_remote_descriptor_annotations(manifest_obj, "remote child manifest")
        child_internal_mt = manifest_obj.get("mediaType")
        if child_internal_mt is not None and child_internal_mt != child_desc_mt:
            raise OciDistributionError(
                f"Remote child manifest mediaType {child_internal_mt!r} != descriptor {child_desc_mt!r}."
            )
    elif top_mt in ALLOWED_MANIFEST_MEDIA_TYPES:
        child_digest = actual_top_digest
        manifest_obj = top_obj
    else:
        raise OciDistributionError(f"Remote top mediaType {top_mt!r} is not whitelisted.")

    if expected_child_digest is not None and child_digest != expected_child_digest:
        raise OciDistributionError(
            f"Remote childDigest {child_digest} != expected {expected_child_digest}."
        )

    config_desc = manifest_obj.get("config")
    if not isinstance(config_desc, dict):
        raise OciDistributionError("Remote manifest missing config descriptor.")
    config_mt = config_desc.get("mediaType")
    if config_mt not in ALLOWED_CONFIG_MEDIA_TYPES:
        raise OciDistributionError(f"Remote config mediaType {config_mt!r} is not whitelisted.")
    config_digest = validate_digest(config_desc.get("digest"), "remote config digest")
    if expected_config_digest is not None and config_digest != expected_config_digest:
        raise OciDistributionError(
            f"Remote configDigest {config_digest} != expected {expected_config_digest}."
        )

    cfg_resp = client.request("GET", f"/v2/{repo_path}/blobs/{config_digest}")
    if cfg_resp.status != 200:
        raise OciDistributionError(f"Anonymous read-back of config blob failed (HTTP {cfg_resp.status}).")
    if sha256_digest(cfg_resp.body) != config_digest:
        raise OciDistributionError("Remote config blob SHA-256 mismatch.")
    config_obj = parse_strict_json(cfg_resp.body, "remote config blob")
    if (
        not isinstance(config_obj, dict)
        or config_obj.get("os") != EXPECTED_PLATFORM_OS
        or config_obj.get("architecture") != EXPECTED_PLATFORM_ARCH
        or config_obj.get("variant")
    ):
        raise OciDistributionError("Remote config blob is not linux/amd64.")
    rootfs = config_obj.get("rootfs")
    if not isinstance(rootfs, dict) or rootfs.get("type") != "layers":
        raise OciDistributionError("Remote config blob rootfs.type must be 'layers'.")
    diff_ids_raw = rootfs.get("diff_ids")
    if not isinstance(diff_ids_raw, list) or not all(isinstance(item, str) for item in diff_ids_raw):
        raise OciDistributionError("Remote config blob rootfs.diff_ids must be a list of digests.")
    for idx, diff_id in enumerate(diff_ids_raw):
        validate_digest(diff_id, f"remote config diff_ids[{idx}]")
    cfg = config_obj.get("config")
    if (
        not isinstance(cfg, dict)
        or cfg.get("User") != EXPECTED_DOCKERFILE_USER
        or cfg.get("WorkingDir") != EXPECTED_DOCKERFILE_WORKDIR
        or tuple(cfg.get("Entrypoint") or ()) != EXPECTED_DOCKERFILE_ENTRYPOINT
        or tuple(cfg.get("Cmd") or ()) != EXPECTED_DOCKERFILE_CMD
        or (cfg.get("Labels") or {}).get("org.opencontainers.image.source") != EXPECTED_DOCKERFILE_LABEL_SOURCE
        or EXPECTED_DOCKERFILE_ENV_HOME not in (cfg.get("Env") or [])
    ):
        raise OciDistributionError("Remote config blob runtime settings do not match locked H1.2 contract.")

    layers_raw = manifest_obj.get("layers")
    if not isinstance(layers_raw, list) or not layers_raw:
        raise OciDistributionError("Remote manifest missing layers.")
    if len(diff_ids_raw) != len(layers_raw):
        raise OciDistributionError(
            f"Remote manifest layer count ({len(layers_raw)}) != config diff_ids count ({len(diff_ids_raw)})."
        )
    layer_digests: list[str] = []
    for idx, layer_desc in enumerate(layers_raw):
        if not isinstance(layer_desc, dict):
            raise OciDistributionError(f"Remote layer[{idx}] is not a JSON object.")
        _check_remote_descriptor_annotations(layer_desc, f"remote layer[{idx}]")
        layer_mt = layer_desc.get("mediaType")
        if layer_mt not in ALLOWED_LAYER_MEDIA_TYPES:
            raise OciDistributionError(f"Remote layer[{idx}] mediaType {layer_mt!r} is not whitelisted.")
        ldigest = validate_digest(layer_desc.get("digest"), f"remote layer[{idx}] digest")
        lsize = layer_desc.get("size")
        if type(lsize) is not int or lsize < 0:
            raise OciDistributionError(f"Remote layer[{idx}] invalid size {lsize!r}.")
        layer_digests.append(ldigest)

        if verify_layer_bytes:
            hasher = _CountingSha256()
            lresp = client.request(
                "GET",
                f"/v2/{repo_path}/blobs/{ldigest}",
                stream_to_hasher=hasher,
            )
            if lresp.status != 200:
                raise OciDistributionError(
                    f"Anonymous read-back of layer {ldigest} failed (HTTP {lresp.status})."
                )
            if hasher.size != lsize:
                raise OciDistributionError(
                    f"Anonymous read-back layer {ldigest} size mismatch: descriptor={lsize}, actual={hasher.size}."
                )
            if f"sha256:{hasher.hexdigest()}" != ldigest:
                raise OciDistributionError(f"Anonymous read-back layer {ldigest} SHA-256 mismatch.")
        else:
            lresp = client.request("HEAD", f"/v2/{repo_path}/blobs/{ldigest}")
            if lresp.status != 200:
                raise OciDistributionError(
                    f"Anonymous HEAD of layer {ldigest} failed (HTTP {lresp.status})."
                )

    return ReadbackResult(
        repository=repository,
        tag=tag,
        digest=actual_top_digest,
        child_digest=child_digest,
        config_digest=config_digest,
        layer_digests=tuple(layer_digests),
        verified_layer_bytes=verify_layer_bytes,
        anonymous=True,
    )


def verify_release_image_readback(
    *,
    image: ImageDescriptorRecord,
    registry: str,
    role: str,
    mode: str,
    version: str,
    build_id: str,
    verify_layer_bytes: bool = True,
    allow_insecure_http: bool = False,
    trusted_auth_hosts: frozenset[str] | None = None,
    ca_bundle_path: Path | None = None,
) -> ReadbackResult:
    """Anonymously verifies a `kodex-release/v2` `ImageDescriptorRecord` against remote OCI manifest/child/config/layers."""
    expected_repository = derive_repository(registry, role, mode)
    if image.repository != expected_repository:
        raise OciDistributionError(
            f"Release image repository {image.repository!r} != derived {expected_repository!r} for role={role!r}, mode={mode!r}."
        )
    return verify_remote_readback(
        registry=registry,
        role=role,
        mode=mode,
        version=version,
        build_id=build_id,
        expected_digest=image.digest,
        expected_child_digest=image.child_digest,
        expected_config_digest=image.config_digest,
        verify_layer_bytes=verify_layer_bytes,
        allow_insecure_http=allow_insecure_http,
        trusted_auth_hosts=trusted_auth_hosts,
        ca_bundle_path=ca_bundle_path,
    )
