# 问数（MCP）耗时压测报告

采集日期：2026-12-09
环境：本地 Docker Compose（askdata-server 19528 / model-proxy 19529 / Qdrant 63330 / MySQL 3307）
调用入口：`POST /api/v1/mcp/mcp_question`（`stream=false`），鉴权 `X-SQLBOT-TOKEN: Bearer ...`
数据源：17 张表 / 109 字段；embedding `bge-m3:latest`（Ollama 11434，经 model-proxy `/embed/v1`）

## 一、压测结果

单线程串行，服务端已预热（启动期表/数据源向量回填完成）：

| 场景 | 问题 | 耗时 | 缓存状态 |
|---|---|---|---|
| 缓存命中（完全相同）第 1 次 | 统计各年级班级数量 | 11.35s | 冷启动，embedding 服务未完全预热 |
| 缓存命中（完全相同）第 2 次 | 统计各年级班级数量 | **1.49s** | entities + sql 双命中（相似度 1.000） |
| 缓存命中（完全相同）第 3 次 | 统计各年级班级数量 | **1.41s** | 双命中 |
| 缓存命中（相似表述） | 每个年级有多少个班级 | **2.11s** | 双命中（相似度 0.854） |
| 缓存命中（相似表述） | 各年级的班级数是多少 | 5.40s | 双命中，embedding 服务波动 |
| 未命中（全新问题） | 每个班平均有多少名学生 | 7.33s | 完整链路 |
| 未命中（全新问题） | 列出所有老师的姓名和科目 | 4.62s | 完整链路 |

结论：**缓存命中稳定 1.4-2.1s；未命中 4.6-7.3s**。冷启动首次或 embedding 服务波动时会出现 5-11s 的偶发高值。

## 二、优化前基线（历史实测）

| 阶段 | 优化前累计耗时 | 说明 |
|---|---|---|
| EXTRACT_KEYWORDS | ~3061ms | 实体抽取 LLM，同步调用 |
| CHOOSE_TABLE | ~4180ms | 表召回（+1107ms） |
| GENERATE_SQL | ~5371ms | SQL 生成 LLM（+1191ms） |
| EXECUTE_SQL | ~5390ms | +19ms |
| GENERATE_CHART / PICTURE | 0 | MCP 已通过 `withChart` 默认跳过 |

优化前缓存未命中约 5-7s，相似问题重复问也是 5-7s（无缓存）。

## 三、已实施优化及效果

| 优化项 | 提交 | 效果 |
|---|---|---|
| MCP `withChart` 参数，默认 false | `4176f78` | 跳过图表 LLM + SSR 出图（约 1.2-2.1s） |
| 表召回仿 Dify 策略 + embedding 配置修复 | `5511ac0`/`cd61fc7` | 向量召回不再降级词法，表多时语义兜底 |
| SQL 生成缓存（Qdrant 查询向量直存） | `2063ac4` | 相似问题复用 SQL，省 LLM 生成 |
| 关键词抽取缓存（`askdata-kw_cache`） | `2865ad3` | 省实体抽取 LLM（~3s） |
| embed 短时缓存（10s TTL / 200 LRU） + 术语批量召回 | `b417c89` | 3 个关键词 3 次远程 embed → 1 次 |
| 框架 Qdrant `deleteByMetadata` 包 `must` | `7dd1c7068` | 定时清理从 730 次 400 → 0 |
| 框架 akali `StringRedisTemplate` 隔离 | `002039aa4` | 修复产品启动 Bean 冲突 |

综合效果：缓存命中从 11-32s 降到 **1.4-2.1s**（约 10-15 倍）。

## 四、剩余瓶颈与进一步优化方向

压测日志显示缓存命中请求内部仍有约 **1.2-1.4s** 消耗在 `buildSqlMessages` → `buildSchemaText`（表召回），但它**只用于计算 `contextHash` 查缓存**——缓存命中时根本不调 LLM，schema 提示词完全没用到。

### 可优化点：轻量 contextHash

现状（鸡生蛋问题）：

```
查缓存需要 contextHash → contextHash 来自完整 sqlMessages → buildSqlMessages 必须跑表召回（1.2s）
```

方案：用"上下文版本号"替代完整 messages 哈希作为上下文指纹：

- `core_table` / `core_field` 的 `MAX(update_time)` + 勾选表 ID 列表哈希（schema 版本）
- 术语 / SQL 示例表的 `MAX(update_time)`（知识版本）
- `customPromptText` + `historyMessages` 文本哈希
- 用户权限标识（列权限影响 schema）

收益：缓存命中时跳过表召回，预计 **1.4-2.1s → 0.5-0.8s**。

风险：指纹必须覆盖所有影响 SQL 生成的上下文维度，漏掉某个会导致"上下文已变但仍命中旧 SQL"。需要逐项核对 `buildSqlMessages` 的输入，并在配置变更处主动失效缓存。

### 其他方向

1. **启动回填错峰/限速**：表/数据源向量回填占用 embedding 服务时，在线 embed 从 0.4s 涨到 3-9s，是冷启动首次问数 11s 的主因。可把回填限速或延后到低峰。
2. **embedding 连接池/本地缓存持久化**：model-proxy → Ollama 冷启动模型加载 ~6.7s，可预热。
3. **缓存预热**：对高频固定问题预生成 SQL 与实体，避免首次问数走完整链路。
4. **未命中链路并行化**：术语召回（DB + 批量 embed）与表召回（embed + Qdrant）互不依赖，可并行；但 `matchText` 是表召回输入，需接受用原始问题做表召回的精度损失。

## 五、测量方法备注

- 耗时取客户端 `time.time()` 差值，含 HTTP 往返与 SSE 帧推送。
- 服务端 `/mcp/sse` 长连接日志（95-110s）是连接保持，不是请求耗时，不计入统计。
- `chat_log` 在 MCP 路径不落库，阶段耗时通过服务端应用日志时间戳比对得出。
- 单次样本受 embedding 服务波动影响较大，结论以多次重复的中位数为准。
