# ExAI - Minecraft 智能助手插件

[![Version](https://img.shields.io/badge/version-2.0.1-blue)](pom.xml)
[![License](https://img.shields.io/badge/license-MIT-green)](#license)

**Languages / 语言**: [简体中文](README.md) · [English](README_EN.md)

ExAI 是一款基于大语言模型的 Minecraft 服务器智能助手插件，通过玩家和管理员共同构建的服务器专有数据库，为服务器玩家提供智能问题功能。

v2.0.1 更新
- 玩家问答采用 Agentic RAG，结合混合检索和只读配置查询。
- Web 管理端支持文件白名单分页和玩家问答测试，可查看工具参数错误及修正建议。

---

## 系统架构

图中央展示 Agentic RAG 如何根据检索证据和模型答复，在知识库回答与只读 Agent 补查之间进行路由。

[![ExAI 系统架构与 Agentic RAG 路由](docs/architecture-zh.svg)](docs/architecture-zh.svg)

[查看中文大图](docs/architecture-zh.svg) · [English diagram](docs/architecture-en.svg)

## 功能特性

### 1. 玩家问题智能回复
- 监听玩家聊天消息，检测问句关键词，异步调用 AI 生成回答，广播到公屏，冷却时间可配置，配备防刷屏系统。
- 玩家也可通过箱子界面对ai进行提问，实现24小时自动解决玩家疑问。

### 2. Agentic RAG 智能问答

- **混合检索**结合向量检索与 BM25，既能理解不同问法，也能匹配道具名、任务名等关键词。
- **问答路由**优先使用知识库证据。模型明确判定证据不足或在生成时拒答，且管理员已设置文件白名单时，才会调用只读 Agent。
- **只读 Agent** 可以在白名单内查找 YAML 文件、搜索关键词并按行读取配置，无法修改文件。
- 玩家可提交问答，管理员审核通过后纳入知识库，并可按配置发放奖励。

### 3. 知识自动采集系统
- 监听公屏「玩家提问 → 他人回答 →（提问者感谢）」的对话流，自动沉淀为知识
- 由 AI 结合上下文做二元初审（不打分），过滤搞笑/不正经/无意义回复
- 通过初审的问答带标识进入待审核队列，交 OP 复核

### 4. Web AI 终端

管理终端可以查看 YAML 配置并生成修改预览，待管理员确认后写入。玩家问答测试终端使用玩家侧的只读 Agent 和独立的文件白名单。

#### 为 Web AI 添加 Skill

1. 在插件数据目录中创建 `plugins/ExAI/skills/config-audit/SKILL.md`，保存为 UTF-8。
2. 写入以下示例，或根据你自己的运维流程调整正文。

   ```markdown
   ---
   name: config-audit
   description: 排查 Minecraft 插件配置、定位设置项或核对配置当前值时使用。
   ---
   # 排查插件配置

   1. 确认插件目录、YAML 文件和配置键。
   2. 读取当前值，向管理员报告文件和配置键。
   3. 如果管理员要求改值，先生成修改预览，等待确认。
   ```

3. 执行 `/exai reload`，然后在 Web AI 中提出相关问题，例如「帮我核对 ExAI 当前的语言设置」。模型会根据 `description` 选择 Skill，再调用 `read_skill` 读取正文。

`name` 必须与目录名一致，可使用小写英文字母、数字和单个连字符，最多 64 字符，首尾须为字母或数字。`description` 最多 1024 字符，文件最大 64 KiB。移除或更新文件后再次重载即可。服务器日志会报告加载失败的文件。Skill 正文可能随模型请求和 Web AI 会话保存，请勿在其中填写密钥。首版支持 `SKILL.md` 正文，配置写入继续使用现有预览和确认流程。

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
4. YAML 模式可编辑 `plugins/ExAI/knowledge/knowledge.yml` 添加服务器知识
5. 执行 `/exai reload` 重载配置

---

## 配置说明

### 切换语言与升级

在 `plugins/ExAI/config.yml` 中设置 `language: zh_CN` 使用简体中文，或设置 `language: en_US` 使用英文。执行 `/exai reload` 并刷新 Web 管理页。这是全服设置，已有知识条目和自定义文案会保留原文。

要自定义消息，请编辑 `plugins/ExAI/lang/zh_CN.yml` 或 `en_US.yml`，保留 `{0}` 等占位符。升级后缺少的新词条优先使用插件内置的同语言文案，再回退到内置简体中文。无需删除自定义文件。

将公聊触发词、回复后缀、菜单标题和奖励货币名称设为 `"@lang"`（保留引号），即可跟随当前语言。插件也能识别旧版默认值。自定义内容优先，设为 `llm.chatResponseSuffix: ""` 可关闭后缀。自定义触发词用英文逗号分隔，例如 `"怎么,如何,?,how,what"`。英文按完整单词匹配，忽略大小写。

### 可选的 Web 管理服务

在控制台执行 `/exai webpasswd <用户名> <密码>` 设置管理员凭据。密码至少 12 个字符，不含空格。将 `webui.enabled` 设为 `true` 并重载，在服务器本机访问 `https://127.0.0.1:8080`。缺少 `plugins/ExAI/webui.p12` 时插件会生成自签名证书，浏览器会提示证书不受信任。若使用自己的 PKCS#12 证书，请设置 `webui.tls.keyStore` 和 `webui.tls.password`，并通过证书覆盖的地址访问。

### 配置示例

将所需字段合并到现有配置。全部选项见[内置配置文件](src/main/resources/config.yml)。

```yaml
language: zh_CN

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
# 启用后在服务器本机浏览器访问 https://127.0.0.1:<port>。
# 默认加载 plugins/ExAI/webui.p12，文件不存在时自动生成自签名证书。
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
  chatKeywords: "@lang"
  chatResponseCD: 60          # 冷却时间（秒）
  chatResponseEnabled: true   # 是否启用公屏聊天回复
  chatResponseSuffix: "@lang"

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
  title: "@lang"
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
        currencyName: "@lang"
      items:
        - material: DIAMOND
          amount: 1
        - material: APPLE
          amount: 5
```

### 文件布局

知识库、对话日志和待审核数据的存储位置取决于 `storage.type`。

**`storage.type: yml`（默认，无需 MySQL）**
```
plugins/ExAI/
├── config.yml                      # 主配置
├── lang/                           # 自定义语言文件
├── knowledge/knowledge.yml         # 知识库内容
└── data/
    ├── ai_log.yml                  # AI 对话日志
    ├── pending_knowledge.yml       # 待审核知识
    ├── pending_count.yml           # 玩家待审核计数
    └── pending_rewards.yml         # 待发放奖励
```

**`storage.type: mysql`**

插件通过 `exai_knowledge` 表读写知识库，对话日志与待审核数据也存入 MySQL。配置与语言文件仍保存在本地。

> 升级时，如果目标文件不存在，插件会将旧版数据目录根部的 `knowledge.yml` 迁移到 `knowledge/` 子目录。

---

## 命令

| 命令 | 权限 | 说明 |
|------|------|------|
| `/exai help` | 所有人 | 显示帮助信息 |
| `/exai opengui` | 所有人 | 打开 ExAI 主菜单 |
| `/exai reload` | `exai.op` | 重载插件配置 |
| `/exai question <玩家> <问题>` | `exai.op` | 为在线玩家测试提问，答案返回给命令执行者 |
| `/exai webpasswd <用户名> <密码>` | 控制台或 OP | 设置 Web 管理员凭据 |
| `/exai import <文件名>` | `exai.op` | 从 `plugins/ExAI/import/` 导入文档并提交审核 |
| `/exai rag ids` | `exai.op` | 立即补齐缺失的知识语义 ID |
| `/exai rag idregen <ID>` | `exai.op` | 重新生成指定知识 ID 并更新测试集引用 |
| `/exai rag dataset` | `exai.op` | 打开独立的RAG测试数据集管理与标注界面 |
| `/exai rag test` | `exai.op` | 异步运行检索与回答质量评估 |
| `/exai rag status` | `exai.op` | 查看 ID/评估任务进度 |
| `/exai rag cancel` | `exai.op` | 请求取消当前评估 |
| `/exai rag report` | `exai.op` | 查看最近一次评估摘要和报告路径 |

知识条目缺少 `id` 时，插件会在启动、重载和新增知识后的向量库重建过程中调用当前大模型生成稳定的英文 `snake_case` ID；模型不可用时暂用 `legacy_` 哈希 ID 并在下次重试。管理员可通过主界面的“RAG测试数据集”按钮或 `/exai rag dataset` 独立管理测试集，也可在历史对话 GUI 中对日志执行 `Shift+右键` 开始标注。点击问题、参考答案或知识 ID 后直接通过聊天栏输入，完成后自动返回标注面板。YAML 模式的测试集保存在 `plugins/ExAI/evaluation/test-set.yml`；MySQL 模式保存在 `exai_evaluation_case` 表，两种模式互不混用。详细报告始终保存在 `plugins/ExAI/evaluation/results/`。

---

OP 始终有管理权限。委派管理权限的节点默认为 `exai.op`，可通过 `knowledge.knowledgeReview.opPermission` 修改。

## 常见问题

### Q: 公屏聊天没有反应？
检查配置：
1. `llm.chatResponseEnabled` 是否为 `true`
2. `llm.chatResponseCD` 指定的冷却时间是否已结束
3. 消息是否包含 `llm.chatKeywords` 中的关键词

### Q: AI 回答为空或质量差？
1. 检查当前存储模式下的知识库是否有相关内容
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
