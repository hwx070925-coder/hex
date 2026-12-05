# 《无名》豆包中转 Worker

此 Worker 只负责把《无名》的 OpenAI 兼容请求转发到火山方舟，不需要改 App 页面。

## Cloudflare Dashboard 部署

1. 打开 https://dash.cloudflare.com/ ，进入 **Workers & Pages**。
2. 创建 Worker，名称可用 `wuming-doubao-relay`。
3. 进入 Worker 的 **Edit code**，用本目录的 `doubao-relay.js` 完整替换示例代码并部署。
4. 进入 **Settings → Variables and Secrets**，新增两个 Secret：
   - `ARK_API_KEY`：火山方舟 API Key
   - `RELAY_ACCESS_TOKEN`：你自己生成的一串长随机访问令牌（不要与方舟 Key 相同）
5. 保存并重新部署。不要把真正的 API Key 或访问令牌写进代码或提交到 GitHub。

部署后会得到一个类似 `https://wuming-doubao-relay.<你的账户子域>.workers.dev` 的地址。

## 《无名》现有模型设置

在模型预设中选择 **自建中转 · Cloudflare Worker**：

- Base URL：`https://<你的 Worker 域名>/v1`
- Model：`ark/doubao-seed-2-1-lite-260915`
- API Key：填写上一步设置的 `RELAY_ACCESS_TOKEN`（这是中转访问令牌，不是火山方舟 Key）

Worker 必须同时配置 `ARK_API_KEY` 和 `RELAY_ACCESS_TOKEN`。App 只保存中转访问令牌；真正的火山方舟 Key 只留在 Worker Secret 中。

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
- Worker 必须验证 `RELAY_ACCESS_TOKEN`，然后使用服务端的 `ARK_API_KEY` 请求火山方舟。
- 火山方舟 Key 不会进入 App 配置或浏览器请求。
- 访问令牌仍会保存在本机模型档案中，不要把它发给别人；当前版本尚无速率限制，不要公开分享令牌。
