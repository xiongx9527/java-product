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

轻量指纹优化后（2026-12-09 12:57，启动回填完成、服务预热）：

| 场景 | 问题 | 耗时 | 缓存状态 |
|---|---|---|---|
| 缓存命中（完全相同） | 统计各年级的班级数 | **1.26s / 1.92s** | 双命中（相似度 1.000），SQL md5 一致 |
| 缓存命中（相似表述） | 统计各年级班级数量 | **1.94s** | 双命中（相似度 0.997） |
| 未命中（全新问题） | 列出所有老师的姓名和科目 | 6.49s | 完整链路 |

结论：**缓存命中稳定 1.2-2.0s；未命中 4.6-7.3s**。冷启动首次或 embedding 服务波动时会出现 5-30s 的偶发高值（启动期 17 张表向量回填占用 embedding 服务时，单次 embed 从 0.4s 涨到 3-9s）。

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
| 轻量上下文指纹（缓存命中跳过表召回） | `056d654` | 查缓存不再构建完整 messages；schema 用批量内容签名 + matchText |
| 启动回填后台错峰 + 在线请求避让 | `dc040f5` | 回填延迟 60s、逐条节流 500ms、检测活跃问数则暂停 |

综合效果：缓存命中从 11-32s 降到 **1.2-2.0s**（约 10-15 倍）。

冷启动对照（回填错峰前后）：

| 场景 | 优化前 | 优化后 |
|---|---|---|
| 冷启动首问（新问题） | 43.93s（500） | **8.35s** |
| 回填期间缓存命中 | 持续 5-6s | 首条 6.79s，之后 **1.1-1.4s** |

根因：启动期 17 张表向量回填与在线问数争抢 embedding 服务，且 Ollama `bge-m3` 单次 embed 波动 0.4-5.0s。`OnlineRequestTracker` 让回填在检测到在线请求时暂停，根治竞争。

## 四、轻量指纹的维度核对

实现前逐项核对 `buildSqlMessages` 的全部输入（即 `sqlContextHash` 排除当前问题后覆盖的内容），确认轻量签名等价：

| 原 messages 组成 | 轻量指纹对应维度 | 来源 |
|---|---|---|
| `system` identity / `user` rules | 数据源类型 / 动态源标识 | `dsId` / `dynamic.getType()` |
| `user` schema（表结构 + 列权限 + 外键） | 全量勾选表 + 字段 + 列权限 + 表关系内容签名 | `contextSchemaSignature(dsId)`（2 次批量查询，避免 N+1） |
| 问题相关的 TOP-N 选表 | `matchText`（扩展关键词） | `knowledge.getExpandedKeywords()` |
| `user` custom_prompt | `customPromptText` | 调用点现成变量 |
| `user` terminologies | `terminologyText` | `knowledge` 现成变量 |
| `user` sql 样例 | `sqlExamples` | `knowledge` 现成变量 |
| 多轮历史 | `historyMessages` | 调用点现成变量 |
| 动态源 schemaExtra | `tableSqlTemplates` / `tableRules` | `dynamic` 现成变量 |

`schemaContextSignature` 覆盖全部表结构内容（表名/注释/字段名/类型/注释/列权限/表关系），任一变更都会改变签名；`matchText` 保留问题维度，防止"语义相似但需要不同表"的问题误命中。单测验证表注释、字段注释、新增字段、新增表均触发签名变化。

注：指纹算法与旧版不同，升级后旧缓存条目自然失效（无害，下次问数重建）。

## 五、剩余瓶颈与进一步优化方向

预热后缓存命中仍约 1.2-2.0s，剩余开销来自关键词缓存查询与 SQL 缓存查询各一次 `embed(question)`、知识准备、DB 记录与 SSE 推送，已无单次大瓶颈。

### 其他方向

1. **缓存命中跳过知识准备**：日志显示命中时「关键词缓存命中 → SQL 缓存命中」仍有约 1.0s，这段是术语/示例/提示词召回与多次 DB 读写，命中时都不用于 LLM。做法是把 `contextHash` 降级为不含 `matchText`/术语/示例的静态指纹，先查缓存、命中则跳过 `prepare()`。预计 1.2s → 0.5s；风险是问题隔离只剩向量相似度（阈值 0.85）+ schema，语义相似但需不同术语的问题可能误命中，需显式确认后实施。
2. **embedding 服务预热**：model-proxy → Ollama 冷启动模型加载 ~6.7s，单次 embed 波动 0.4-5.0s，是冷启动首问 8.35s 的主因。
3. **缓存预热**：对高频固定问题预生成 SQL 与实体，避免首次问数走完整链路。
4. **未命中链路并行化**：术语召回（DB + 批量 embed）与表召回（embed + Qdrant）互不依赖，可并行；但 `matchText` 是表召回输入，需接受用原始问题做表召回的精度损失。

## 六、测量方法备注

- 耗时取客户端 `time.time()` 差值，含 HTTP 往返与 SSE 帧推送。
- 服务端 `/mcp/sse` 长连接日志（95-110s）是连接保持，不是请求耗时，不计入统计。
- `chat_log` 在 MCP 路径不落库，阶段耗时通过服务端应用日志时间戳比对得出。
- 单次样本受 embedding 服务波动影响较大，结论以多次重复的中位数为准。
