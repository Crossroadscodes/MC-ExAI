# ExAI — AI Assistant Plugin for Minecraft

[![Version](https://img.shields.io/badge/version-2.0.1-blue)](pom.xml)
[![License](https://img.shields.io/badge/license-MIT-green)](#license)

**Languages / 语言**: [简体中文](README.md) · [English](README_EN.md)

ExAI is an LLM-powered AI assistant plugin for Minecraft servers. It answers players' questions using a server-specific knowledge base built collaboratively by players and administrators.

What's new in v2.0.1

- Player questions use Agentic RAG with hybrid retrieval and read-only configuration lookups.
- The Web panel paginates the file allowlist. The player test terminal shows tool argument errors and suggested corrections.

---

## Architecture

The center column shows how Agentic RAG routes player questions based on retrieved evidence and the model's response.

[![ExAI architecture showing knowledge ingestion, player questions, administration, storage and evaluation](docs/architecture-en.svg)](docs/architecture-en.svg)

[Full-size diagram](docs/architecture-en.svg) · [中文架构图](docs/architecture-zh.svg)

## Features

### 1. Intelligent answers to player questions

- Listens to player chat, detects question keywords, generates AI answers asynchronously, and broadcasts them to public chat. Includes a configurable cooldown and anti-spam protection.
- Players can also ask the AI questions through a chest GUI for automated, around-the-clock assistance.

### 2. Agentic RAG

- **Hybrid retrieval** combines vector search with BM25 to match both paraphrases and exact item or quest names.
- **Question routing** starts with knowledge base evidence. If the model explicitly reports insufficient evidence or declines to answer, the router checks for a file allowlist before calling the agent.
- **The read-only agent** can list, search and read lines from allowlisted YAML files. It cannot edit them.
- Players can contribute questions and answers to the shared knowledge base. Administrators can approve submissions and issue configurable rewards.

### 3. Automatic knowledge collection

- Watches public-chat conversations following the pattern “player asks → someone answers → (asker thanks)” and collects potential knowledge.
- The AI performs a context-aware, pass/fail preliminary review (without scoring) to filter out jokes, unserious replies, and meaningless content.
- Passing Q&A pairs are tagged and added to the pending queue for an operator to review.

### 4. Web AI terminal

The admin terminal can inspect YAML and preview changes for approval. The player question test terminal uses the player's read-only agent and its own file allowlist.

#### Add a Skill to Web AI

1. Create `plugins/ExAI/skills/config-audit/SKILL.md` as a UTF-8 file.
2. Paste this example and adapt the instructions to your server.

   ```markdown
   ---
   name: config-audit
   description: Inspect Minecraft plugin settings, locate a configuration key or check its current value.
   ---
   # Inspect plugin settings

   1. Identify the plugin directory, YAML file and key.
   2. Read the current value and report the file and key to the administrator.
   3. If the administrator requests a change, preview it and wait for confirmation.
   ```

3. Run `/exai reload` and ask “Which language does ExAI currently use?” The model uses `description` to select a Skill and calls `read_skill` to load its instructions.

The directory and `name` must match. Use up to 64 lowercase letters, digits and single hyphens. Start and end with a letter or digit. Limit the description to 1,024 characters and the file to 64 KiB. Reload after updates or removal and check the server log for load errors. Keep credentials out of Skills because the model and stored web sessions can receive their contents.

---

## Installation

### Requirements

- Minecraft Spigot server 1.12.2+
- Java 8+
- MySQL 5.7+ (only required for `storage.type: mysql`; not needed in `yml` mode)

### Steps

1. Download `ExAI.jar` and place it in the `plugins` directory.
2. Restart the server. The plugin will generate its default configuration.
3. Edit `config.yml`:
   - Choose `storage.type`: `yml` (default, no database required) or `mysql`.
   - For `mysql`, enter your MySQL connection details under `storage-data`.
   - Set your LLM API key (Alibaba Cloud DashScope).
4. In YAML mode, optionally edit `plugins/ExAI/knowledge/knowledge.yml` to add server knowledge.
5. Run `/exai reload` to reload the configuration.

---

## Configuration

### Language and upgrades

Set `language: en_US` in `plugins/ExAI/config.yml` for English or `language: zh_CN` for Simplified Chinese. Run `/exai reload` and refresh the admin page. This is a server-wide setting. Existing knowledge entries and your custom text keep their original language.

To customize messages, edit `plugins/ExAI/lang/en_US.yml` or `zh_CN.yml` and preserve placeholders such as `{0}`. After an upgrade, missing keys fall back to the bundled file for the selected language, then to bundled Simplified Chinese. There is no need to delete your customized files.

Keep the quotes around `"@lang"` to use localized defaults for chat triggers, the reply suffix, the GUI title and the reward currency. ExAI also recognizes the previous stock defaults. Custom values take precedence. Set `llm.chatResponseSuffix: ""` to disable the suffix. Separate custom triggers with commas, for example `"?,how,what,where"`. English words match whole words regardless of case.

### Optional web access

Set the administrator credentials from the console with `/exai webpasswd <username> <password>`. Use a password of at least 12 characters without spaces. Enable `webui.enabled`, reload and open `https://127.0.0.1:8080` on the server. ExAI generates a self-signed certificate if `plugins/ExAI/webui.p12` is missing. Browsers warn about this certificate. To use your own PKCS#12 file, set `webui.tls.keyStore` and `webui.tls.password` and use a hostname covered by the certificate.

### Example settings

Merge these fields into the existing file. See the [bundled configuration](src/main/resources/config.yml) for all options.

```yaml
language: en_US

# ==================== Storage mode ====================
# mysql: use MySQL;  yml: use local YAML files
storage:
  type: yml

# ==================== Storage data (only used in mysql mode) ====================
storage-data:
  address: "127.0.0.1:3306"
  database: "database"
  username: "username"
  password: "your-password"

# ==================== Local web administration ====================
webui:
  enabled: false
  port: 8080

# ==================== LLM config ====================
llm:
  baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1"
  model: "qwen-plus"
  apiKey: "your-api-key"
  # Answer temperature (0~1): lower = stricter / less prone to hallucination; 0.2~0.3 recommended for factual Q&A
  temperature: 0.3
  # Public-chat trigger keywords
  chatKeywords: "@lang"
  chatResponseCD: 60          # cooldown in seconds
  chatResponseEnabled: true
  chatResponseSuffix: "@lang"

# ==================== Embedding config ====================
# Leave apiKey empty to reuse llm.apiKey.
# baseUrl is an OpenAI-compatible v1 root; requests use <baseUrl>/embeddings.
embedding:
  baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1"
  apiKey: ""
  model: "text-embedding-v3"
  dimensions: 1024

# ==================== Assistant ====================
assistant:
  name: "ExAI"

# ==================== GUI ====================
gui:
  title: "@lang"
  charNumPerLine: 30

# ==================== Knowledge base ====================
knowledge:
  minSimilarity: 0.35        # minimum similarity threshold
  maxDocs: 3                 # max KB docs injected per answer (fewer = less chance of a stitched-together wrong answer; 3~5 recommended)
  maxPendingKnowledgePerPlayer: 30
  # AI pre-review for player book submissions: non-compliant content (jokes/ads/off-topic/clearly wrong/meaningless) is blocked
  playerSubmitReview:
    enabled: true
  # Auto knowledge collection: watch "player asks -> someone answers -> (asker thanks)" and queue after AI pre-review
  autoCollect:
    enabled: true
    answerWindowSeconds: 60  # answers from others within this many seconds of the question count as candidates
    thanksWindowSeconds: 20  # wait window for the asker's thanks after an answer; review still runs when it elapses
    minAnswerLength: 4       # minimum character length to filter out too-short answers
    notifyReviewers: true    # notify online reviewers when a new entry is collected
    thanksKeywords: "thanks,thank you,thx,solved"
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

### File layout

The storage mode determines where ExAI saves knowledge, chat logs and review data.

**`storage.type: yml` (default, no MySQL needed)**
```
plugins/ExAI/
├── config.yml                      # main config
├── lang/                           # message overrides
├── knowledge/knowledge.yml         # approved knowledge
└── data/
    ├── ai_log.yml                  # AI chat log
    ├── pending_knowledge.yml       # pending submissions
    ├── pending_count.yml           # per-player pending count
    └── pending_rewards.yml         # rewards awaiting delivery
```

**`storage.type: mysql`**

ExAI reads and writes knowledge in the `exai_knowledge` table. Chat logs and pending reviews also use MySQL. Configuration and language files stay local.

> When upgrading, ExAI moves the old top-level `knowledge.yml` into `knowledge/` if the destination does not exist.

---

## Commands

| Command | Permission | Description |
|---|---|---|
| `/exai help` | everyone | Show help |
| `/exai opengui` | everyone | Open the ExAI menu |
| `/exai reload` | `exai.op` | Reload plugin settings |
| `/exai question <player> <q>` | `exai.op` | Test a question for an online player. The command sender receives the answer. |
| `/exai webpasswd <username> <password>` | Console or OP | Set the web administrator credentials |
| `/exai import <file>` | `exai.op` | Import a document from `plugins/ExAI/import/` for review |
| `/exai rag ids` | `exai.op` | Fill missing semantic knowledge IDs |
| `/exai rag idregen <ID>` | `exai.op` | Regenerate an ID and update test references |
| `/exai rag dataset` | `exai.op` | Open the standalone RAG dataset manager and annotation GUI |
| `/exai rag test` | `exai.op` | Run retrieval and answer-quality evaluation asynchronously |
| `/exai rag status` | `exai.op` | Show ID/evaluation progress |
| `/exai rag cancel` | `exai.op` | Request cancellation of the active evaluation |
| `/exai rag report` | `exai.op` | Show the latest summary and report path |

When a knowledge entry has no `id`, ExAI uses the configured LLM during startup, reload, and post-add rebuilds to generate a stable English `snake_case` ID. If the model is unavailable, a temporary `legacy_` hash ID keeps RAG operational and the plugin retries later. Administrators can manage the dataset from the main GUI's RAG dataset button or `/exai rag dataset`, and can still use `Shift+Right-click` on chat history to annotate a log. Click the question, reference answer, or knowledge IDs and enter the value in chat; the annotation panel reopens automatically. YAML mode stores cases in `plugins/ExAI/evaluation/test-set.yml`; MySQL mode uses the `exai_evaluation_case` table, and the two datasets remain separate. Detailed reports are stored under `plugins/ExAI/evaluation/results/`.

Operators have admin access. The permission for delegated administrators defaults to `exai.op` and can be set in `knowledge.knowledgeReview.opPermission`.

---

## FAQ

### Q: Public chat is silent — no reply.
Check:
1. `llm.chatResponseEnabled` is `true`
2. The cooldown set by `llm.chatResponseCD` has elapsed.
3. The message contains at least one keyword from `llm.chatKeywords`

### Q: AI answers are empty or low quality.
1. Check the knowledge entries in the active storage backend.
2. Lower `knowledge.minSimilarity` to match more documents

### Q: Approving knowledge doesn't pay rewards.
1. Make sure Vault is installed
2. Check `knowledge.knowledgeReview.rewards.vault.enabled` is `true`

### Q: How do I switch between MySQL and YAML?
1. Change `storage.type` in `config.yml` to either `mysql` or `yml`
2. Run `/exai reload` or restart the server
3. Note: the two modes do **not** auto-sync data — back up before switching if you need to keep history

### Q: I'm upgrading from a version that used `gamehelp.txt`. What do I need to do?
Nothing. When the plugin sees a `gamehelp.txt` but no `knowledge.yml`, it migrates entries automatically on first startup and logs how many were imported.

### Q: Auto-collection isn't picking anything up.
1. Make sure `knowledge.autoCollect.enabled` is `true`
2. Collection needs "question → someone else's answer": the answer must be a non-question, non-thanks message of length ≥ `minAnswerLength`, posted within `answerWindowSeconds`
3. Answers go through AI pre-review; joking / meaningless / off-topic ones are silently dropped (look for `[auto-collect] AI review rejected` in the log)
4. Nothing is stored when the AI service is unavailable — check the console log

### Q: Will auto-collection dump junk into the knowledge base?
No. Nothing is written directly. Every collected Q&A first passes AI pre-review and then enters the **pending review queue**, where an OP must manually approve it in the review GUI before it's added to the knowledge base.

---

## License

MIT License

---

## Contributing

Issues and pull requests are welcome!
