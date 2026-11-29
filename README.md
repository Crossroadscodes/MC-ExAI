# ExAI - Minecraft 智能助手插件

[![Version](https://img.shields.io/badge/version-1.0.8-blue)](https://github.com/Crossroadscodes/MC-ExAI/releases/tag/v1.0.8)
[![License](https://img.shields.io/badge/license-MIT-green)](LICENSE)

**Languages / 语言**: [简体中文](README.md) · [English](README_EN.md)

ExAI 是一款基于大语言模型的 Minecraft 服务器智能助手插件，通过玩家和管理员共同构建的服务器专有数据库，为服务器玩家提供智能问题功能。

v1.0.8 更新
- 增加混合检索
- 优化文档增强逻辑
- 优化 RAG 评估数据集标记
---

## 功能特性

### 1. 玩家问题智能回复
- 监听玩家聊天消息，检测问句关键词，异步调用 AI 生成回答，广播到公屏，冷却时间可配置，配备防刷屏系统。
- 玩家也可通过箱子界面对ai进行提问，实现24小时自动解决玩家疑问。
### 2. 知识库检索系统（RAG）
- OP 基于服务器特定知识构建向量知识库，为 AI 提供缺少的服务器相关知识。
- 玩家也提交问题与答案共建知识库，管理员采纳后发放奖励，可配置采纳后获取的奖励。
### 3. 知识自动采集系统
- 监听公屏「玩家提问 → 他人回答 →（提问者感谢）」的对话流，自动沉淀为知识
- 由 AI 结合上下文做二元初审（不打分），过滤搞笑/不正经/无意义回复
- 通过初审的问答带标识进入待审核队列，交 OP 复核
### 4. Web端CLI
- 提供一系列Tool Function用于编辑服务端插件配置，支持会话管理和对话回滚功能。
- 终端使用随插件打包的 Markdown 解析器，支持表格、有序和嵌套列表、任务清单、链接、HTTPS 图片、引用、删除线和代码块。模型输出的原始 HTML 以文本显示。
- 会话侧栏每条记录有“删除”按钮，二次确认后永久删除该会话的聊天、执行进度及 `.json` / `.bak` / 临时文件 / 损坏快照，并取消待确认修改；已经保存的配置不会回滚，独立调试日志及配置修改审计记录保留。执行中的会话禁止删除。删除当前会话后切换到空白新会话，删除其他会话不影响当前输入。接口为受登录和 Origin 校验保护的 `POST /api/cli/session/delete`，请求 `{"id":"会话ID"}`；不存在返回 404，执行中返回 409。前端交互测试可运行 `node --test src/test/js/admin-session-delete.test.cjs`。
- 每次任务最多请求模型 20 轮，达到上限后保存进度并暂停。点击“继续任务”、输入 `/continue` 或单独输入“继续”可恢复；普通新需求会结束旧暂停任务并取消其待确认预览。
- 新聊天记录完整保存，模型上下文独立保留工具调用与结果；超过预算时自动摘要旧内容。摘要复用已配置模型，会产生额外调用，但不计入任务的 20 轮额度。
- `webui.ai` 可设置 `maxIterations`（20）、`recentMessageGroups`（8）和 `summaryMaxChars`（4000）。历史字符预算由插件计算，已知模型上下文窗口时取窗口数值的 80%（向下取整），否则使用 100000 字符。系统提示词单独添加。
- `webui.ai.debug` 默认 `false`。设为 `true` 后执行 `/exai reload`，工具调试日志按天追加到 `plugins/ExAI/logs/tool-debug/YYYY-MM-DD.jsonl`，记录工具开始/结束、任务与调用 ID、轮次、文件/键路径、耗时、结果数量、错误状态及恢复标记。配置值、搜索词、返回正文和原始异常消息不写入日志；日志保留目标路径等元数据，请限制访问并按需归档或清理。关闭后停止写入，已有日志保留，会话存档不受影响。
- 同一调试日志增加 `phase_start` / `phase_progress` / `phase_finish` / `phase_error` 分阶段耗时：`stage=checkpoint` 为执行循环中的检查点保存（包括等待存储锁、刷盘和备份），`checkpoint=tool_result` 可通过 `callId` 对应工具结果落盘；`context_prepare` 为上下文整理，`context_summary` 为其中每次实际摘要调用，`model_request` 为下一轮模型请求与响应处理。`phaseId` 配对阶段，`durationMs` 使用单调时钟；上下文阶段包含摘要耗时，不能与子阶段简单相加。只记录字符数、消息数和耗时，不记录摘要/提示词正文。
- 流式 `model_request` 的 `firstResponseMs` 表示从请求阶段开始到首个可解析 SSE 数据块，`firstOutputMs` 表示到首个内容、推理或工具调用片段；对应里程碑会立即写入 `phase_progress`，完整响应耗时写入 `phase_finish`。这些并非 HTTP 首字节或精确 Token 时间，非流式调用不伪造首块指标。请求总耗时包含响应处理与用量统计落盘。前端无论是否开启 debug，都会显示“保存进度 / 整理上下文 / 压缩历史 / 等待模型响应”及完成耗时；debug 关闭时不额外写阶段日志。
- 记忆保存于 `plugins/ExAI/web-ai-sessions/<会话ID>.json`，使用临时文件替换及 `.bak` 恢复。旧 `web-ai-sessions.json` 自动迁移并保留原文件；迁移完成标记为 `web-ai-sessions-migration.json`。距最后对话超过 30 天的会话在访问时清理。
- Token 每日汇总独立保存于 `plugins/ExAI/data/token-usage/summary.json`，使用缩进 JSON，按日期列出 `totals` 总计和 `models` 模型明细，字段为 `calls`、`unknownCalls`、`promptTokens`、`completionTokens`、`totalTokens`。正常请求只更新汇总；只有用量未知的请求追加到 `plugins/ExAI/logs/token-usage-unknown/YYYY-MM-DD.log`，每条使用多行缩进 JSON 并空行分隔，附中文原因说明，保留时间、模型、流式状态、耗时、异常类型及 HTTP 状态码等。`.log` 是多个 JSON 对象组成的文本日志，不是 JSONL 或单个 JSON 文档。不记录密钥、对话正文、完整响应或原始异常消息。
- 首次读取时自动迁移旧 `data/token-usage.json`，成功写入新汇总后把原件归档至 `data/token-usage/legacy/`；已有新汇总优先，不合并旧文件以免重复计数。旧 `logs/token-usage-*.jsonl` 转为 `logs/token-usage-unknown/legacy/*.log`，原件归档到该目录的 `raw/` 子目录；不覆盖已有归档，迁移失败保留原件。旧的 unknown 次数无法追溯补全原因；日志不自动清理，可按需归档或删除。
- 重启或连接中断后需明确继续，不自动重放已有结果的工具。待确认预览仍保留原有 10 分钟期限，重启后失效，需要重新生成并确认；历史配置值在修改前仍需核实。
- 尚处于测试阶段，可能存在风险，欢迎提供反馈

#### 统一配置搜索：先定位，再精读
- 路径错误与权限错误分别返回：`SCOPE_MISMATCH` 表示 `file` 不在指定 `directory` 内，需修正参数（两者都相对 `plugins/`，例如 `directory=CMI`、`file=CMI/config.yml`）；`OUTSIDE_PLUGINS` 表示路径或链接越过插件根目录；`ACCESS_DENIED` 才表示操作系统或运行环境拒绝访问。文件不存在仍返回 `NOT_FOUND`，批量扫描中的权限跳过计入 `skipped_counts.access_denied`。主 `config.yml` 没有特殊禁读规则。
- 模型通过 `search_config` 查找和读取 YAML。`action=search` 是默认操作，搜索原文中的键名、内容和注释。定位后用 `action=read_lines`，传入 `file` 和 `start_line` 读取上下文，可选 `line_count`（默认 50，最多 100），通过 `next_line` 继续。已知具体键时用 `action=get_value`，传入 `file` 和 `path` 直接读取解析后的值。写入仍须 `propose_yaml_set` 后人工确认。
- 旧工具名 `list_yaml_keys`、`search_yaml_keys`、`search_yaml_values`、`search_file_content`、`read_yaml_snippet`、`read_yaml_lines`、`get_yaml_value` 继续接受历史会话和已有 API 调用。模型与 HTTP 工具发现列表只展示统一入口。
- 原文脱敏解析器随插件独立打包并重定位，不依赖服务端是否公开 SnakeYAML，避免与不同 Bukkit/Spigot 版本的内部 YAML 库冲突。`mvn verify` 会在打包后隔离服务端 YAML 依赖，直接验证最终 JAR 的搜索与脱敏；仅运行 `mvn test` 不能验证打包依赖完整性。运行依赖缺失/链接冲突会记录 `tool_error` / `task_error`，并向网页返回任务失败，而非直接断开流。
- 搜索操作用 Java 流式扫描 `plugins/` 下的 `.yml/.yaml` 原文，包含注释。只对有原文候选的文件建立安全视图，返回相对文件路径、从 1 开始的行号和最长 160 字符的脱敏片段。需要列出某节子项时，按行读取完整缩进块。
- 支持 `directory`、`file`、`keyword` / `keywords`（合计最多 10 个，每个最多 1000 字符）、`case_sensitive`（默认 `false`）、`match_mode`（默认 `any`）。`all` 要求全部搜索词/表达式在同一物理行命中；每个命中行只返回一次。默认字面匹配，`regex: true` 使用随插件重定位打包的 RE2/J 1.8，支持分组、分支、量词、字符类和锚点，不支持环视、反向引用或跨行搜索，也不会降级到 Java 回溯正则。无效表达式返回 `INVALID_REGEX`。
- 盘点插件配置时，传 `directory` 和 `result_mode: files`，省略 `file` 以递归搜索子目录。每个匹配的 YAML 文件返回一项，`match_type: file_name` 只有路径，`match_type: line` 携带第一处脱敏后的命中行。默认 `result_mode: lines` 逐行返回。`scope_type` 表示本次搜索的是目录还是单文件。
- `limit` 默认 30，范围 1–100，按当前模式计文件或行。出现 `next_cursor` 时，保持目录、文件、词、匹配选项和结果模式不变，将它作为下一次的 `cursor` 继续。游标包含带签名的字节位置，续查不重读该文件此前的正文。对应文件修改/删除时返回 `SEARCH_CHANGED`；查询不匹配、游标损坏或插件重新加载使签名失效时返回 `INVALID_CURSOR`，此时从头搜索。目录增删不提供跨请求快照。
- 单次最多扫描 100 个 YAML 文件、约 16 MiB 原文字节，在行边界暂停（最多额外读取一个不超过 2 MB 的长行），单文件仍限 2 MB；结果满页也立即暂停，不为全目录总数继续扫描。`pause_reason` 为 `result_limit`、`file_budget`、`byte_budget` 或 `exhausted`。响应的 `scanned_files`、`scanned_bytes`、`candidate_files`、`parsed_files`、`cache_hits`、`redaction_bytes`、`duration_ms` 都是本次请求计数；扫描字节不含脱敏额外读取，也不含缓冲器预读。没有精确的全目录命中总数，也不做全局相关性排序。
- `scan_complete` 表示遍历结束，`complete` 还要求本次没有跳过项；`skipped_counts` 和最多 100 条 `skipped` 解释权限/读盘错误、符号链接、二进制、无效 UTF-8、超大文件、无效/不安全 YAML 等情况。跳过项或尚有游标都不能作为“不存在配置”的依据。
- 原文搜索和 `action=read_lines` 共用源码位置脱敏，覆盖嵌套秘密值、流式映射、块标量和锚点。只在完整脱敏行仍命中时返回结果。无法建立安全视图时，读行返回 `SOURCE_UNAVAILABLE`。脱敏依据敏感键名及已识别的秘密值。安全视图缓存最多 64 个文件，源文件大小合计最多 16 MiB，按规范路径、修改时间和大小复用。确认修改及回滚会主动失效。外部编辑器若保留这些元数据，需重启插件清除旧缓存。
- 调试模式额外记录原文扫描、解析、缓存与暂停指标，搜索词、正则、正文及游标仍不写入调试日志。

例如，调用 `search_config`：
```json
{"directory":"MythicMobs","keywords":["佣兵","mercenary"],"limit":30}
```
或者使用正则定位配置键（JSON 中反斜杠需转义）：
```json
{"directory":"MythicMobs","keyword":"^\\s*(reward|rewards)\\s*:","regex":true,"limit":30}
```

#### 历史结构化搜索兼容接口（不向模型暴露）
- 新请求使用上面的 `search_config`。以下规则适用于旧接口。
- `search_yaml_keys` / `search_yaml_values` 保留原工具名及单个 `keyword` 参数，也支持 `keywords` 数组（合计 1–10 个词）。`match_mode: "any"` 用于同义词，`"all"` 要求同一结果的键路径、值、文件名上下文覆盖所有词。值搜索匹配完整字符串、多行值及列表/映射内容，仅返回的预览截为 80 字符；敏感路径及嵌套敏感值仍脱敏，不按秘密值内容命中。
- `directory` 指定相对 `plugins/` 的插件目录，省略时两个工具均搜索插件根目录，不跟随当前终端目录；`file` 可限定单个 YAML，`path` 限定键/节前缀。`include_comments: true` 为值搜索增加原始全文注释匹配，返回行号及脱敏预览，不把引号内的 `#` 或块标量当注释；注释搜索仅在未指定 `path` 时启用。
- 文件按相对路径稳定排序，`file_offset` / `file_limit` 选择文件批次（默认及最大 100 个）；`offset` / `limit` 选择该批的结果页（默认 30，最大 100）。**先保持其他参数不变，按 `next_offset` 取完当前批结果，再按 `next_file_offset` 切换批次并把 `offset` 归零。** 文件增删或内容改变后应从头搜索，分页不提供跨请求快照。
- 响应包含 `total_files`、`scanned_files`（成功读取解析数）、`processed_files`（本批尝试数）、`total_matches`（本批命中总数）、`cache_hits` / `cache_misses`。`scan_complete` 表示无后续文件批次，`results_complete` 表示当前批无后续结果页；`complete` 还要求本次无跳过项。`skipped_counts` 汇总过大、无效 YAML、权限/读盘错误、读时变化、符号链接等原因，`skipped` 最多列出 100 条明细，跳过不等于没有匹配。
- `matched_in` / `matched_fields` 区分 `file`、`path`、`value`、`comment`，按相关性排序；文件名命中每文件只返回一条，不扩散到所有键。`per_file_limit` 默认 5，是每轮多样化排序组大小而非丢弃上限，同文件其余命中可在后续结果页取回。排序仅针对本批文件，并非全目录的全局排名。
- 解析缓存按规范文件路径、修改时间、大小复用，LRU 最多 128 个文件、源文件大小合计最多 32 MB。确认修改及回滚会主动失效缓存；目录枚举仍在每次请求执行。外部工具若同时保留修改时间和大小，需重启插件以清除可能的旧缓存。

例如，调用 `search_yaml_values`：
```json
{"directory":"MythicMobs","keywords":["佣兵","mercenary"],"match_mode":"any","include_comments":true,"file_limit":100,"limit":30}
```
---

## 安装

### 环境要求

- Minecraft Spigot 服务端 1.12.2+
- Java 1.8+
- MySQL 5.7+（仅 `storage.type: mysql` 时需要；选 `yml` 模式可省略）

### 安装步骤

1. 下载 `ExAI.jar` 放入 `plugins` 目录
2. 重启服务器，插件将自动生成默认配置
3. 修改 `config.yml` 中的配置：
   - 选择 `storage.type`：`yml`（默认，无需数据库）或 `mysql`
   - 若选 `mysql`，填写 `storage-data` 下的 MySQL 连接信息
   - 大模型 API Key（阿里云 DashScope）
4. （可选）编辑 `knowledge.yml` 添加游戏知识库内容
5. 执行 `/exai reload` 重载配置

---

## 配置说明

完整配置示例：

```yaml
# ==================== 存储模式 ====================
# mysql: 使用 MySQL；yml: 使用本地 YAML 文件
storage:
  type: yml

# ==================== 存储数据（仅 mysql 模式使用）====================
storage-data:
  address: "127.0.0.1:3306"
  database: "database"
  username: "username"
  password: "your-password"

# ==================== Web 管理服务（仅本机访问） ====================
# 启用后在服务器本机浏览器访问 http://127.0.0.1:<port>。
webui:
  enabled: false
  port: 8080

# ==================== 大模型配置 ====================
llm:
  baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1"
  model: "qwen-plus"
  apiKey: "your-api-key"
  # AI 回答温度 (0~1)：越低越严谨、越不容易产生幻觉，事实问答建议 0.2~0.3
  temperature: 0.3
  # 公屏聊天触发关键词
  chatKeywords: "吗,呢,么,嘛,咋,啥,谁,哪,哪里,哪儿,哪个,多少,多久,为何,为啥,为什么,如何,怎么,怎么办,怎么做,怎么用,怎么样,怎么回事,怎么搞,是不是,是否,能不能,可不可以,？,?"
  chatResponseCD: 60          # 冷却时间（秒）
  chatResponseEnabled: true   # 是否启用公屏聊天回复
  chatResponseSuffix: "(可以通过ESC菜单直接与我对话哦~)"

# ==================== Embedding / 向量配置 ====================
# apiKey 留空时复用 llm.apiKey。
# baseUrl 应为 OpenAI 兼容接口的 v1 根路径；实际请求地址为 <baseUrl>/embeddings。
embedding:
  baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1"
  apiKey: ""
  model: "text-embedding-v3"
  dimensions: 1024

# ==================== 助手配置 ====================
assistant:
  name: "ExAI"

# ==================== GUI配置 ====================
gui:
  title: "ExAI 对话助手"
  charNumPerLine: 30         # 每行字符数

# ==================== 知识库配置 ====================
knowledge:
  minSimilarity: 0.35        # 最小相似度阈值
  maxDocs: 3                 # 单次回答最多注入的知识库文档数（越少越不易拼凑出错误答案，建议 3~5）
  maxPendingKnowledgePerPlayer: 30
  # 玩家书本提交的 AI 初审：不符合规定(玩笑/广告/答非所问/明显错误/无意义)的不允许上传
  playerSubmitReview:
    enabled: true
  # 公屏问答自动采集：监听「玩家提问→他人回答→(提问者感谢)」并由 AI 初审后入队
  autoCollect:
    enabled: true
    answerWindowSeconds: 60  # 提问后多少秒内的他人回答视为候选回答
    thanksWindowSeconds: 20  # 回答出现后等待提问者感谢的时间窗(秒)，窗口结束仍会照常初审
    minAnswerLength: 4       # 过滤过短回答的最小字符数
    notifyReviewers: true    # 采集到新条目时是否提示在线审核员
    thanksKeywords: "谢谢,感谢,thx,thanks,3q,谢了,多谢,懂了,明白了,学到了,解决了,有用"
  knowledgeReview:
    opPermission: "exai.op"
    rewards:
      vault:
        enabled: true
        amount: 100
        currencyName: "微光币"
      items:
        - material: DIAMOND
          amount: 1
        - material: APPLE
          amount: 5
```

### 文件布局

知识库始终以 YAML 格式存储为 `knowledge.yml`。AI 日志/待审核数据则取决于 `storage.type`：

**`storage.type: yml`（默认，无需 MySQL）**
```
plugins/ExAI/
├── config.yml                      # 主配置
├── knowledge.yml                   # 知识库内容
└── data/
    ├── ai_log.yml                  # AI 对话日志
    ├── pending_knowledge.yml       # 待审核知识
    └── pending_count.yml           # 玩家待审核计数
```

**`storage.type: mysql`**
```
plugins/ExAI/
├── config.yml
└── knowledge.yml                   # 仍走本地 YAML
# AI 日志、待审核知识、计数 → MySQL 三张表
```

> 升级提示：旧版本如使用 `gamehelp.txt`，插件首次启动会自动迁移到 `knowledge.yml`。

---

## 命令

| 命令 | 权限 | 说明 |
|------|------|------|
| `/exai help` | 所有人 | 显示帮助信息 |
| `/exai opengui` | 所有人 | 打开 ExAI 主菜单 |
| `/exai reload` | OP | 重载插件配置 |
| `/exai question <玩家> <问题>` | OP | 向指定玩家发送问题（测试用） |
| `/exai rag ids` | `exai.op` | 立即补齐缺失的知识语义 ID |
| `/exai rag idregen <ID>` | `exai.op` | 重新生成指定知识 ID 并更新测试集引用 |
| `/exai rag dataset` | `exai.op` | 打开独立的RAG测试数据集管理与标注界面 |
| `/exai rag test` | `exai.op` | 异步运行检索与回答质量评估 |
| `/exai rag status` | `exai.op` | 查看 ID/评估任务进度 |
| `/exai rag cancel` | `exai.op` | 请求取消当前评估 |
| `/exai rag report` | `exai.op` | 查看最近一次评估摘要和报告路径 |

知识条目缺少 `id` 时，插件会在启动、重载和新增知识后的向量库重建过程中调用当前大模型生成稳定的英文 `snake_case` ID；模型不可用时暂用 `legacy_` 哈希 ID 并在下次重试。管理员可通过主界面的“RAG测试数据集”按钮或 `/exai rag dataset` 独立管理测试集，也可在历史对话 GUI 中对日志执行 `Shift+右键` 开始标注。点击问题、参考答案或知识 ID 后直接通过聊天栏输入，完成后自动返回标注面板。YAML 模式的测试集保存在 `plugins/ExAI/evaluation/test-set.yml`；MySQL 模式保存在 `exai_evaluation_case` 表，两种模式互不混用。详细报告始终保存在 `plugins/ExAI/evaluation/results/`。

---

## 常见问题

### Q: 公屏聊天没有反应？
检查配置：
1. `llm.chatResponseEnabled` 是否为 `true`
2. 冷却时间 `llm.chatResponseCD` 是否大于 0
3. 消息是否包含 `llm.chatKeywords` 中的关键词

### Q: AI 回答为空或质量差？
1. 检查 `knowledge.yml` 知识库内容是否丰富
2. 调整 `knowledge.minSimilarity` 阈值（降低可匹配更多文档）

### Q: 知识审核没有奖励？
1. 检查 Vault 插件是否安装
2. 检查 `knowledge.knowledgeReview.rewards.vault.enabled`

### Q: 如何在 MySQL 与 YAML 之间切换？
1. 修改 `config.yml` 中 `storage.type` 为 `mysql` 或 `yml`
2. 执行 `/exai reload` 或重启服务器
3. 注意：两种模式的数据不会自动互相迁移；需要切换数据请提前备份

### Q: 升级前用的是 `gamehelp.txt`，怎么办？
插件检测到 `gamehelp.txt` 存在而 `knowledge.yml` 不存在时，会在首次启动自动迁移并打印迁移条数，无需手动处理。

### Q: 公屏自动采集没有反应 / 采集不到内容？
1. 确认 `knowledge.autoCollect.enabled` 为 `true`
2. 采集依赖「提问 → 他人回答」：回答需是非问句、非感谢，且长度 ≥ `minAnswerLength`，并在 `answerWindowSeconds` 内出现
3. 回答会经 AI 初审，搞笑/无意义/答非所问的会被静默丢弃（日志可见 `[自动采集] AI初审未通过`）
4. AI 服务不可用时不会入库；可查看控制台日志确认

### Q: 自动采集会不会把垃圾消息塞进知识库？
不会直接入库。所有采集到的问答都要先过 AI 初审，再进入**待审核队列**等 OP 在审核 GUI 中人工复核批准后才会写入知识库。

---

## License

MIT License

---

## 贡献

欢迎提交 Issue 和 Pull Request！
