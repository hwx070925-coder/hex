/**
 * Wuming -> Volcengine Ark (Doubao) OpenAI-compatible relay.
 *
 * Deploy as a Cloudflare Worker. Set ARK_API_KEY as a Worker secret.
 * App Base URL: https://<worker-name>.<account-subdomain>.workers.dev/v1
 * App model: ark/doubao-seed-2-1-lite-260915
 * Leave the app API Key blank when ARK_API_KEY is configured on the Worker.
 */
const UPSTREAM = "https://ark.cn-beijing.volces.com/api/v3";
const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Authorization, Content-Type, Accept",
  "Access-Control-Max-Age": "86400",
  "Vary": "Origin"
};

function withCors(headers) {
  const out = new Headers(headers || {});
  for (const [key, value] of Object.entries(CORS)) out.set(key, value);
  return out;
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: withCors({ "Content-Type": "application/json; charset=utf-8" })
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: withCors() });
    }
    if (request.method === "GET" && url.pathname === "/health") {
      return json({ ok: true, service: "wuming-doubao-relay" });
    }
    if (request.method !== "POST" ||
        !["/v1/chat/completions", "/v1/embeddings"].includes(url.pathname)) {
      return json({ error: { message: "仅支持 /v1/chat/completions 和 /v1/embeddings" } }, 404);
    }

    let body;
    try {
      body = await request.json();
    } catch (_) {
      return json({ error: { message: "请求体不是有效 JSON" } }, 400);
    }

    const incomingModel = String(body.model || "").trim();
    if (!incomingModel) {
      return json({ error: { message: "缺少 model 字段" } }, 400);
    }

    let upstreamModel = incomingModel;
    if (incomingModel.startsWith("ark/")) {
      upstreamModel = incomingModel.slice(4);
    } else if (url.pathname === "/v1/embeddings" && env.ARK_EMBEDDING_MODEL) {
      upstreamModel = env.ARK_EMBEDDING_MODEL;
    } else if (url.pathname === "/v1/chat/completions") {
      return json({ error: { message: "豆包模型名请使用 ark/<模型ID> 格式" } }, 400);
    }

    // Require a separate client token so a public workers.dev URL cannot be
    // abused to spend the owner's Ark quota. Keep both values as Worker Secrets.
    const relayToken = String(env.RELAY_ACCESS_TOKEN || "");
    if (!relayToken || !env.ARK_API_KEY) {
      return json({ error: { message: "中转服务尚未配置 RELAY_ACCESS_TOKEN / ARK_API_KEY" } }, 503);
    }
    const suppliedToken = String(request.headers.get("Authorization") || "").replace(/^Bearer\\s+/i, "");
    if (suppliedToken !== relayToken) {
      return json({ error: { message: "中转访问令牌不正确" } }, 401);
    }

    body.model = upstreamModel;
    const upstreamPath = url.pathname.replace(/^\/v1\//, "/");
    const upstreamUrl = UPSTREAM + upstreamPath;
    const headers = new Headers({
      "Authorization": "Bearer " + env.ARK_API_KEY,
      "Content-Type": "application/json",
      "Accept": request.headers.get("Accept") || "application/json"
    });

    let upstream;
    try {
      upstream = await fetch(upstreamUrl, {
        method: "POST",
        headers,
        body: JSON.stringify(body),
        redirect: "manual"
      });
    } catch (error) {
      return json({ error: { message: "连接火山方舟失败", detail: String(error).slice(0, 240) } }, 502);
    }

    const responseHeaders = new Headers(upstream.headers);
    for (const name of ["content-encoding", "content-length", "transfer-encoding", "connection"]) {
      responseHeaders.delete(name);
    }
    return new Response(upstream.body, {
      status: upstream.status,
      statusText: upstream.statusText,
      headers: withCors(responseHeaders)
    });
  }
};
