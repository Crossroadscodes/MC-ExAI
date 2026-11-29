# ExAI — AI Assistant Plugin for Minecraft

[![Version](https://img.shields.io/badge/version-1.0.8-blue)](https://github.com/Crossroadscodes/MC-ExAI/releases/tag/v1.0.8)
[![License](https://img.shields.io/badge/license-MIT-green)](LICENSE)

**Languages / 语言**: [简体中文](README.md) · [English](README_EN.md)

ExAI is an LLM-powered AI assistant plugin for Minecraft servers. It answers players' questions using a server-specific knowledge base built collaboratively by players and administrators.

What's new in v1.0.8:

- Added hybrid retrieval.
- Improved document augmentation logic.
- Improved RAG evaluation dataset labeling.

---

## Features

### 1. Intelligent answers to player questions

- Listens to player chat, detects question keywords, generates AI answers asynchronously, and broadcasts them to public chat. Includes a configurable cooldown and anti-spam protection.
- Players can also ask the AI questions through a chest GUI for automated, around-the-clock assistance.

### 2. Knowledge retrieval (RAG)

- Operators build a vector knowledge base with server-specific information, supplying the AI with knowledge it would otherwise lack.
- Players can contribute questions and answers to the shared knowledge base. Administrators can approve submissions and issue configurable rewards.

### 3. Automatic knowledge collection

- Watches public-chat conversations following the pattern “player asks → someone answers → (asker thanks)” and collects potential knowledge.
- The AI performs a context-aware, pass/fail preliminary review (without scoring) to filter out jokes, unserious replies, and meaningless content.
- Passing Q&A pairs are tagged and added to the pending queue for an operator to review.

### 4. Web CLI

- Provides function-calling tools for editing server plugin configurations, with session management and conversation rewind support.
- The terminal bundles a Markdown parser for tables, ordered and nested lists, task lists, links, HTTPS images, quotes, strikethrough, and code blocks. Raw HTML from model output is displayed as text.
- Each sidebar conversation has a **Delete** button with confirmation. Deletion permanently removes its transcript, execution state, primary/backup/temp/corrupt snapshots, and cancels pending previews. Applied configuration changes are not reverted; separate debug logs and configuration-change audit records remain. Executing conversations cannot be deleted. Deleting the active conversation opens a clean session; deleting another preserves the current draft. The authenticated, Origin-checked endpoint is `POST /api/cli/session/delete` with `{"id":"sessionId"}`; missing sessions return 404 and busy sessions return 409. Run frontend interaction tests with `node --test src/test/js/admin-session-delete.test.cjs`.
- Tasks pause after 20 model requests per run. Use **Continue task**, `/continue`, or `继续` to resume saved progress. A new ordinary request ends the paused task and cancels its pending previews.
- New transcripts are stored without the previous 4,000-character truncation. Tool calls and results are stored separately; older context is summarized with the configured model when needed. Summary requests do not consume the task's 20-request allowance.
- Configure `webui.ai.maxIterations` (20), `recentMessageGroups` (8), and `summaryMaxChars` (4000). The plugin sets the history budget to 80% of the known model context window, rounded down, or 100000 characters when the window is unknown. The system prompt is added separately.
- `webui.ai.debug` defaults to `false`. Set it to `true` and run `/exai reload` to append daily tool traces to `plugins/ExAI/logs/tool-debug/YYYY-MM-DD.jsonl`. Events include tool start/finish, task/call IDs, iterations, file/key paths, duration, result counts, error status, and recovery flags. Configuration values, search terms, response bodies, and raw exception messages are excluded. Logs retain target-path metadata: restrict access and archive or prune as needed. Disabling debug stops writes without removing existing logs or affecting session storage.
- The same log includes `phase_start` / `phase_progress` / `phase_finish` / `phase_error`. Stages are `checkpoint` (execution-loop persistence, including storage-lock waits, forced writes, and backups), `context_prepare`, `context_summary` (each actual summary call), and `model_request`. A checkpoint with `checkpoint=tool_result` links to its tool via `callId`; `phaseId` pairs stage events and `durationMs` uses a monotonic clock. Context preparation includes summary time, so parent/child durations must not be added together. Only lengths/counts/timings are logged, never prompt or summary text.
- For streamed model requests, `firstResponseMs` measures time from phase start to the first parsed SSE object; `firstOutputMs` measures time to the first content, reasoning, or tool-call fragment. Milestones are emitted immediately as `phase_progress`; full response time is in `phase_finish`. These are not HTTP time-to-first-byte or exact token timestamps; non-streaming calls omit first-chunk metrics. Full request duration includes response handling and token-usage persistence. Frontend status messages identify saving, context preparation, summarization, and model waiting even with debug off, without writing extra phase logs.
- Sessions are stored in `plugins/ExAI/web-ai-sessions/<sessionId>.json` with temporary-file replacement and `.bak` recovery. The old `web-ai-sessions.json` is migrated and retained; `web-ai-sessions-migration.json` records completion. Sessions expire 30 days after their last conversation, with cleanup on access.
- Daily token totals have their own directory: `plugins/ExAI/data/token-usage/summary.json`. Indented JSON groups each date into `totals` and `models`, with descriptive `calls`, `unknownCalls`, `promptTokens`, `completionTokens`, and `totalTokens` fields. Successful usage reporting only updates this summary. Unknown usage additionally appends to `plugins/ExAI/logs/token-usage-unknown/YYYY-MM-DD.log`: indented multi-line JSON blocks separated by blank lines, including a Chinese reason description and timestamps/model/streaming/duration/error metadata. These `.log` files contain successive JSON objects, not JSONL or one JSON document. Credentials, conversation text, full responses, and raw exception messages are excluded.
- On first access, legacy `data/token-usage.json` is imported and its original archived under `data/token-usage/legacy/` only after the new summary is saved. An existing new summary takes precedence; old totals are not merged twice. Legacy `logs/token-usage-*.jsonl` files are reformatted under `logs/token-usage-unknown/legacy/`, with originals archived in its `raw/` subdirectory. Existing archives are not overwritten; migration failures preserve originals. Reasons cannot be reconstructed for historical unknown totals without diagnostic events. Logs are not automatically pruned; archive or delete as needed.
- Restarted or interrupted tasks require explicit continuation; completed tool calls are not replayed. Pending previews still expire after 10 minutes and are invalidated by restart. Regenerated previews require confirmation, and historical configuration values must be checked before changes.
- Still in testing and may carry risks. Feedback is welcome.

#### Unified configuration search: locate first, then inspect
- Path and permission errors are distinct: `SCOPE_MISMATCH` means `file` is outside the requested `directory`. Both arguments are relative to `plugins/`, so use `directory=CMI` with `file=CMI/config.yml`. `OUTSIDE_PLUGINS` means a path or link escapes the plugin root; `ACCESS_DENIED` means the operating system or runtime rejected access. Missing files still return `NOT_FOUND`; permission failures during batch scans appear in `skipped_counts.access_denied`. The main `config.yml` has no special read prohibition.
- The model uses `search_config` to find and read YAML. The default `action=search` searches keys, values, and comments in the source. Use `action=read_lines` with `file` and `start_line` to read context. Set an optional `line_count` (default 50, maximum 100) and use `next_line` to continue. Use `action=get_value` with `file` and `path` to read a known key's parsed value. Edits require human confirmation after `propose_yaml_set`.
- `list_yaml_keys`, `search_yaml_keys`, `search_yaml_values`, `search_file_content`, `read_yaml_snippet`, `read_yaml_lines`, and `get_yaml_value` remain executable for saved-session recovery and existing API clients. Model and HTTP tool discovery list the unified tool.
- The source-redaction parser is independently bundled and relocated, rather than relying on a server-exposed SnakeYAML package. This avoids collisions with Bukkit/Spigot internals. `mvn verify` exercises search/redaction directly from the packaged JAR in a class loader without server YAML dependencies; `mvn test` alone does not validate packaging completeness. Dependency/linkage failures produce `tool_error` / `task_error` diagnostics and a task failure response instead of silently closing the stream.
- The search action streams `.yml/.yaml` source under `plugins/` in Java, including comments. Only candidate files get a safe source view. Results contain relative file paths, 1-based line numbers, and masked snippets of at most 160 characters. Read the full indented block when listing a section's options.
- Arguments include `directory`, `file`, `keyword` / `keywords` (at most 10 terms, 1000 characters each), `case_sensitive` (default false), and `match_mode` (default any). All-mode requires every term/expression on the same physical line; each matching line appears once. Matching is literal by default. `regex: true` uses shaded RE2/J 1.8: groups, alternation, quantifiers, character classes, and anchors are supported; lookarounds, backreferences, and multiline searches are not. There is no fallback to Java's backtracking engine. Invalid patterns return `INVALID_REGEX`.
- To survey a plugin, set `directory` and `result_mode: files` and omit `file` to search subdirectories recursively. Each matching YAML file produces one result. A `file_name` match contains the path. A `line` match includes the first masked matching line. The default `result_mode: lines` returns individual matching lines. `scope_type` identifies a directory or single-file search.
- `limit` defaults to 30 (1–100) and counts files or lines according to the result mode. Pass `next_cursor` back as `cursor` with identical scope, matching arguments, and result mode. Signed cursors contain byte offsets, so resuming does not reread the previous source prefix. Changed/deleted cursor files produce `SEARCH_CHANGED`; mismatched queries, damaged cursors, or signatures invalidated by plugin reloading produce `INVALID_CURSOR`. Restart the search in either case. Directory changes do not have cross-request snapshot guarantees.
- Each call scans at most 100 YAML files and approximately 16 MiB of source, pausing at line boundaries (up to one additional line within the 2 MB per-file limit). A full result page also stops scanning immediately. `pause_reason` is `result_limit`, `file_budget`, `byte_budget`, or `exhausted`. `scanned_files`, `scanned_bytes`, `candidate_files`, `parsed_files`, `cache_hits`, `redaction_bytes`, and `duration_ms` are per-request metrics. Scanned bytes exclude extra redaction reads and buffer read-ahead. There is no exact corpus-wide match count or global relevance sort.
- `scan_complete` means traversal ended; `complete` additionally requires no skipped entries in this request. `skipped_counts` and up to 100 `skipped` details explain access/I/O errors, symbolic links, binary/invalid UTF-8 data, oversized files, and invalid/unsafe YAML. Skipped files or a remaining cursor are not evidence that a setting is absent.
- Search snippets and `action=read_lines` share source-position redaction for nested secret values, flow mappings, block scalars, and anchors. Hits must still match the complete masked line. If a safe view cannot be built, line reads return `SOURCE_UNAVAILABLE`. Redaction uses sensitive key names and identified secret values. The safe-view cache retains at most 64 files and 16 MiB of source-file sizes, keyed by canonical path, time, and size. Confirmed edits and rewinds invalidate cached views. Restart the plugin if an external editor preserves all these metadata fields.
- Debug logs include raw-search work and pause metrics, but exclude terms, expressions, source text, and cursors.

Example `search_config` arguments:
```json
{"directory":"MythicMobs","keywords":["佣兵","mercenary"],"limit":30}
```
Regex example (backslashes must be escaped in JSON):
```json
{"directory":"MythicMobs","keyword":"^\\s*(reward|rewards)\\s*:","regex":true,"limit":30}
```

#### Legacy structured-search compatibility (hidden from the model)
- New requests use `search_config` above. These rules describe legacy calls.
- `search_yaml_keys` / `search_yaml_values` retain their names and the single `keyword` argument, and also accept a `keywords` array (1–10 distinct terms total). `match_mode: "any"` supports synonyms; `"all"` requires every term within one result's key/value/file-name context. Values are searched in full, including multiline strings and lists/maps; only returned previews are shortened to 80 characters. Secret paths and nested secret values remain masked and cannot match by secret value content.
- `directory` scopes the search to a plugin folder relative to `plugins/`; both tools default to the plugins root, not terminal cwd. `file` selects one YAML file, and `path` restricts a key/section prefix. For value searches, `include_comments: true` adds full raw-comment matching with line numbers and masked previews. Quoted hashes and block scalars are not treated as comments. Comment search is enabled only without a `path` filter.
- Files are sorted by relative path. `file_offset` / `file_limit` select a file batch (default/max 100); `offset` / `limit` select its result page (default 30, max 100). **Exhaust `next_offset` while keeping all other arguments unchanged, then follow `next_file_offset` with `offset` reset to zero.** Restart the search if files or contents change; pagination does not provide a cross-request snapshot.
- Responses expose `total_files`, `scanned_files` (successfully read/parsed), `processed_files` (attempted in this batch), `total_matches` (this batch only), and cache hits/misses. `scan_complete` means no later file batch; `results_complete` means no later result page in this batch. `complete` additionally requires no skipped entries in this request. `skipped_counts` summarizes oversized files, invalid YAML, access/I/O errors, changes during reading, symbolic links, etc. `skipped` lists up to 100 details. Skipped files are not evidence of no matches.
- `matched_in` / `matched_fields` distinguish `file`, `path`, `value`, and `comment`. Results are relevance-ranked; file-name matches appear once per file, not once per key. `per_file_limit` defaults to 5 and is a diversification group size, not a discard limit: remaining hits stay accessible on later pages. Ranking is within the current file batch, not global across all folders.
- An LRU parse cache uses canonical path, modification time, and size, retaining up to 128 files and 32 MB of source-file sizes. Confirmed edits and rewinds invalidate affected entries. Directory enumeration still runs on every request. If an external editor preserves both modification time and size, restart the plugin to clear potentially stale cached content.

Example `search_yaml_values` arguments:
```json
{"directory":"MythicMobs","keywords":["佣兵","mercenary"],"match_mode":"any","include_comments":true,"file_limit":100,"limit":30}
```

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
4. Optionally, edit `knowledge.yml` to add game knowledge.
5. Run `/exai reload` to reload the configuration.

---

## Configuration

Full example:

```yaml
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
  chatKeywords: "?,how,what,why,where,who,when,can,does,is,are"
  chatResponseCD: 60          # cooldown in seconds
  chatResponseEnabled: true
  chatResponseSuffix: "(open the ESC menu to chat with me directly~)"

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
  title: "ExAI Assistant"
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
    thanksKeywords: "谢谢,感谢,thx,thanks,3q,谢了,多谢,懂了,明白了,学到了,解决了,有用"
  knowledgeReview:
    opPermission: "exai.op"
    rewards:
      vault:
        enabled: true
        amount: 100
        currencyName: "Coin"
      items:
        - material: DIAMOND
          amount: 1
        - material: APPLE
          amount: 5
```

### File layout

The knowledge base is always stored as `knowledge.yml`. AI logs and pending-review data depend on `storage.type`:

**`storage.type: yml` (default, no MySQL needed)**
```
plugins/ExAI/
├── config.yml                      # main config
├── knowledge.yml                   # knowledge base
└── data/
    ├── ai_log.yml                  # AI chat log
    ├── pending_knowledge.yml       # pending submissions
    └── pending_count.yml           # per-player pending count
```

**`storage.type: mysql`**
```
plugins/ExAI/
├── config.yml
└── knowledge.yml                   # still local YAML
# AI log, pending knowledge, counts → 3 MySQL tables
```

> Upgrade note: if you previously used `gamehelp.txt`, it will be auto-migrated to `knowledge.yml` on first startup.

---

## Commands

| Command | Permission | Description |
|---|---|---|
| `/exai help` | everyone | Show help |
| `/exai opengui` | everyone | Open the ExAI menu |
| `/exai reload` | OP | Reload plugin config |
| `/exai question <player> <q>` | OP | Push a question to a player (for testing) |
| `/exai rag ids` | `exai.op` | Fill missing semantic knowledge IDs |
| `/exai rag idregen <ID>` | `exai.op` | Regenerate an ID and update test references |
| `/exai rag dataset` | `exai.op` | Open the standalone RAG dataset manager and annotation GUI |
| `/exai rag test` | `exai.op` | Run retrieval and answer-quality evaluation asynchronously |
| `/exai rag status` | `exai.op` | Show ID/evaluation progress |
| `/exai rag cancel` | `exai.op` | Request cancellation of the active evaluation |
| `/exai rag report` | `exai.op` | Show the latest summary and report path |

When a knowledge entry has no `id`, ExAI uses the configured LLM during startup, reload, and post-add rebuilds to generate a stable English `snake_case` ID. If the model is unavailable, a temporary `legacy_` hash ID keeps RAG operational and the plugin retries later. Administrators can manage the dataset from the main GUI's RAG dataset button or `/exai rag dataset`, and can still use `Shift+Right-click` on chat history to annotate a log. Click the question, reference answer, or knowledge IDs and enter the value in chat; the annotation panel reopens automatically. YAML mode stores cases in `plugins/ExAI/evaluation/test-set.yml`; MySQL mode uses the `exai_evaluation_case` table, and the two datasets remain separate. Detailed reports are stored under `plugins/ExAI/evaluation/results/`.

Permission node: `exai.op` (knowledge review).

---

## FAQ

### Q: Public chat is silent — no reply.
Check:
1. `llm.chatResponseEnabled` is `true`
2. `llm.chatResponseCD` > 0
3. The message contains at least one keyword from `llm.chatKeywords`

### Q: AI answers are empty or low quality.
1. Make sure `knowledge.yml` has enough content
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
