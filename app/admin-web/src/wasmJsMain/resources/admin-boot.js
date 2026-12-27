(() => {
    "use strict";
    const boot = document.getElementById("kodex-admin-boot");
    const app = document.getElementById("kodex-admin-app");
    const messageEl = document.getElementById("kodex-admin-boot-message");
    const reloadEl = document.getElementById("kodex-admin-boot-reload");
    let mounted = false;

    function showError(text) {
        if (mounted || !boot || !messageEl) return;
        boot.hidden = false;
        messageEl.setAttribute("role", "alert");
        messageEl.setAttribute("data-error", "true");
        messageEl.textContent = text || "无法加载管理控制台脚本，请检查网络或刷新重试。";
        if (reloadEl) reloadEl.hidden = false;
    }

    document.addEventListener("error", (event) => {
        const target = event && event.target;
        if (target && target.id === "kodex-admin-script") {
            showError("未能加载 kodex-admin-web.js，请确认静态资源已正确嵌入或挂载。");
        }
    }, true);

    window.addEventListener("error", (event) => {
        if (!mounted && event && event.message) {
            showError("初始化失败：" + event.message);
        }
    });

    window.addEventListener("unhandledrejection", (event) => {
        if (!mounted && event) {
            const reason = event.reason && (event.reason.message || String(event.reason));
            showError("启动异常：" + (reason || "未知错误"));
        }
    });

    globalThis.__kodexAdminBoot = Object.freeze({
        markMounted: () => {
            mounted = true;
            if (boot) boot.hidden = true;
            if (app) app.hidden = false;
        },
        showError,
    });
})();
