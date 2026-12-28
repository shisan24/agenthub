/* Hermes 客户端 service worker —— 可安装 / 离线重试页。
   绝不缓存 /api/、/hub/、/auth/、/login、/hub/login。
   安全要点：
   - 只缓存「无跳转」的公开静态资源（res.ok && !res.redirected）；
   - 导航请求遇到非 2xx（401/403/5xx 等鉴权或服务端失败）原样返回，绝不回退旧壳；
   - 完全离线（fetch 抛错）时显示重试页。
   关键坑：导航请求走 fetch() 时若被 302（登录过期 → /hub/login），
   浏览器会拒绝把 redirected 响应交给导航请求（Chrome: "a redirected response
   was used for a request whose redirect mode is not follow"）。必须手动
   转成 Response.redirect(res.url, 302) 再返回。 */
const CACHE = "hermes-shell-v36";
const ASSETS = ["/manifest.webmanifest", "/icon-192.png", "/icon-512.png"];
const OFFLINE_HTML = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Hermes · 离线</title>
<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
background:#0f0f10;color:#ececec;font-family:system-ui,sans-serif;text-align:center;padding:24px}
h1{font-size:18px;margin:0 0 8px}p{color:#9a9aa2;font-size:14px;margin:0 0 18px}
button{background:#d4a24c;border:0;border-radius:10px;padding:10px 18px;font-size:15px;color:#1a1206}</style>
</head><body><div><h1>连不上电脑</h1><p>Hermes 那台电脑现在访问不到。<br>检查网络后重试。</p>
<button onclick="location.reload()">重试</button></div></body></html>`;

function offlineResponse(status) {
  return new Response(OFFLINE_HTML, { status, headers: { "Content-Type": "text/html; charset=utf-8" } });
}

self.addEventListener("install", (e) => {
  e.waitUntil(
    (async () => {
      const c = await caches.open(CACHE);
      for (const p of ASSETS) {
        try {
          const r = await fetch(p, { cache: "no-cache" });
          if (r.ok && !r.redirected) await c.put(p, r);
        } catch {}
      }
      await self.skipWaiting();
    })()
  );
});

self.addEventListener("activate", (e) => {
  e.waitUntil(
    (async () => {
      const keys = await caches.keys();
      await Promise.all(
        keys.filter((k) => k.startsWith("hermes-") && k !== CACHE).map((k) => caches.delete(k))
      );
      await self.clients.claim();
    })()
  );
});

function isAsset(p) {
  return p.startsWith("/assets/") || /\.(webmanifest|png|svg|ico|webp)$/.test(p) || p === "/sw.js";
}

self.addEventListener("fetch", (e) => {
  const req = e.request;
  if (req.method !== "GET") return;
  const url = new URL(req.url);
  if (url.origin !== location.origin) return;
  const p = url.pathname;
  if (p.startsWith("/api/") || p.startsWith("/hub/") || p.startsWith("/auth/") || p === "/login") return;

  if (req.mode === "navigate") {
    e.respondWith(
      (async () => {
        try {
          const res = await fetch(req);
          // 被 302 了（登录过期/等其他站）：不能把 redirected 响应直接交出去
          if (res.redirected) return Response.redirect(res.url, 302);
          // 鉴权失败 / 服务端失败：原样返回，不回退旧壳
          if (!res.ok) return res;
          return res;
        } catch {
          // 断网：显示重试页
          return offlineResponse(503);
        }
      })()
    );
    return;
  }

  if (isAsset(p)) {
    e.respondWith(
      (async () => {
        const hit = await caches.match(req);
        if (hit) return hit;
        try {
          const r = await fetch(req);
          // 仅缓存无跳转的成功响应（登录页 302 之类不会被写进缓存）
          if (r.ok && !r.redirected) {
            const cp = r.clone();
            const c = await caches.open(CACHE);
            c.put(req, cp);
          }
          return r;
        } catch {
          return new Response("", { status: 504 });
        }
      })()
    );
  }
});
