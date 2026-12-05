# 《无名》豆包中转 Worker

此 Worker 只负责把《无名》的 OpenAI 兼容请求转发到火山方舟，不需要改 App 页面。

## Cloudflare Dashboard 部署

1. 打开 https://dash.cloudflare.com/ ，进入 **Workers & Pages**。
2. 创建 Worker，名称可用 `wuming-doubao-relay`。
3. 进入 Worker 的 **Edit code**，用本目录的 `doubao-relay.js` 完整替换示例代码并部署。
4. 进入 **Settings → Variables and Secrets**，新增 Secret：
   - Name：`ARK_API_KEY`
   - Value：火山方舟 API Key
5. 保存并重新部署。不要把真正的 API Key 写进代码或提交到 GitHub。

部署后会得到一个类似 `https://wuming-doubao-relay.<你的账户子域>.workers.dev` 的地址。

## 《无名》现有模型设置

在模型预设中选择 **自建中转 · Cloudflare Worker**：

- Base URL：`https://<你的 Worker 域名>/v1`
- Model：`ark/doubao-seed-2-1-lite-260915`
- API Key：留空（因为密钥已保存在 Worker Secret 中）

如果没有在 Worker 设置 `ARK_API_KEY`，则必须在 App 的 API Key 栏填写火山方舟 Key。优先使用 Worker Secret 方式。

## 测试

浏览器打开 `https://<你的 Worker 域名>/health`，应返回：

```json
{"ok":true,"service":"wuming-doubao-relay"}
```

聊天请求会被转发到 `https://ark.cn-beijing.volces.com/api/v3/chat/completions`。Worker 会把 App 模型名中的 `ark/` 前缀去掉，并使用 Worker Secret 注入 Authorization。

## 记忆向量 Embeddings

Worker 同时开放 `/v1/embeddings`。如要通过 Ark 做向量化，请在 Worker 增加 Secret/变量 `ARK_EMBEDDING_MODEL`，值填写你在火山方舟已开通的 Embedding 模型 ID；《无名》的独立向量接口 Base URL 填同一个 Worker 的 `/v1` 地址。聊天模型与 Embedding 模型不是同一个模型，不能把 Doubao Chat 模型 ID 当作 Embedding 模型 ID。

## 安全说明

- Worker 固定转发到火山方舟域名，不接受用户提供的任意上游 URL。
- CORS 允许 WebView 跨域访问。
- 配置 `ARK_API_KEY` 后，Worker 不使用客户端传入的 Authorization，密钥不会出现在 App 配置里。
- 当前版本没有用户级访问令牌或速率限制。若公开分享 Worker 地址，建议后续增加访问令牌/限流，避免他人消耗你的方舟额度。
