package io.github.stream29.kodex.admin.contract

/** Shared route paths, cookie names, and defaults for the isolated admin panel. */
public object AdminRoutes {
    public const val Healthz: String = "/healthz"
    public const val Readyz: String = "/readyz"
    public const val StaticPrefix: String = "/admin"
    public const val ApiPrefix: String = "/admin/api/v1"

    public const val AuthSession: String = "$ApiPrefix/auth/session"
    public const val AuthLogin: String = "$ApiPrefix/auth/login"
    public const val AuthLogout: String = "$ApiPrefix/auth/logout"

    public const val Tenants: String = "$ApiPrefix/tenants"
    public const val Users: String = "$ApiPrefix/users"

    public const val RuntimeOverview: String = "$ApiPrefix/runtime/overview"
    public const val RuntimeActiveTurns: String = "$ApiPrefix/runtime/active-turns"
    public const val Environments: String = "$ApiPrefix/environments"
    public const val DeviceTokens: String = "$ApiPrefix/access/device-tokens"
    public const val BrowserSessions: String = "$ApiPrefix/access/browser-sessions"

    public const val SystemStatus: String = "$ApiPrefix/system/status"
    public const val SystemPolicy: String = "$ApiPrefix/system/policy"
    public const val AuditLogs: String = "$ApiPrefix/audit-logs"

    public const val DefaultHost: String = "127.0.0.1"
    public const val DefaultPort: Int = 8444
    public const val DefaultSessionTtlSeconds: Long = 3_600L
    public const val DefaultPageLimit: Int = 50
    public const val MaxPageLimit: Int = 200

    public const val PlainSessionCookieName: String = "kodex_admin_session"
    public const val SecureSessionCookieName: String = "__Host-kodex_admin_session"
}

/** Canonical action identifiers persisted to `cloud_admin_audit_logs.action`. */
public object AdminAuditActions {
    public const val LoginSucceeded: String = "admin.login.succeeded"
    public const val LoginFailed: String = "admin.login.failed"
    public const val LoginRateLimited: String = "admin.login.rate_limited"
    public const val Logout: String = "admin.logout"

    public const val TenantCreate: String = "tenant.create"
    public const val TenantRename: String = "tenant.rename"
    public const val TenantDeleteBegin: String = "tenant.delete.begin"
    public const val TenantDeleteFinish: String = "tenant.delete.finish"

    public const val InvitationCreate: String = "invitation.create"
    public const val InvitationRevoke: String = "invitation.revoke"

    public const val UserResetPassword: String = "user.reset_password"
    public const val UserLogoutAll: String = "user.logout_all"
    public const val UserRoleChange: String = "user.role.change"
    public const val UserDeleteBegin: String = "user.delete.begin"
    public const val UserDeleteFinish: String = "user.delete.finish"

    public const val EnvironmentRevoke: String = "env.revoke"
    public const val DeviceTokenRevoke: String = "device_token.revoke"
    public const val BrowserSessionRevoke: String = "browser_session.revoke"

    public const val PolicyUpdate: String = "policy.update"
}
