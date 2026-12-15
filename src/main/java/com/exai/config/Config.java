package com.exai.config;

import com.exai.ExAI;
import com.exai.data.DataContainer;
import com.exai.embedding.DashScopeEmbedding;
import com.exai.embedding.VectorStore;
import com.exai.generators.AnswerGenerator;
import com.exai.i18n.Lang;
import com.exai.listener.PlayerListener;
import com.exai.manager.KnowledgeFileManager;
import com.exai.manager.GameDataLoader;
import com.exai.manager.GameKnowledgeBase;
import com.exai.service.LLMService;
import com.exai.service.KnowledgeReviewService;
import com.exai.service.SkillRegistry;
import com.exai.command.Commands;
import com.exai.storage.MysqlStorage;
import com.exai.storage.YamlStorage;
import com.exai.web.WebServer;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.function.Predicate;
import java.util.concurrent.atomic.AtomicLong;

public class Config {
    private static final AtomicLong KNOWLEDGE_BUILD_VERSION = new AtomicLong();
    public static FileConfiguration config;
    public static final String RAG_AGENT_PATHS = "knowledge.agenticRag.allowedConfigPaths";
    public static volatile List<String> ragAgentPaths = Collections.emptyList();
    public static volatile GameKnowledgeBase knowledgeBase;
    public static AnswerGenerator generator;
    public static String storageType;
    public static String address;
    public static String database;
    public static String username;
    public static String password;
    public static String llmBaseUrl;
    public static String embeddingBaseUrl;
    public static String embeddingApiKey;
    public static String embeddingModel;
    public static int embeddingDimensions;
    public static String llmModel;
    public static double llmTemperature;
    public static double minSimilarity;
    public static int maxDocs;
    public static double hybridEmbeddingWeight;
    public static double hybridBm25Weight;
    public static int hybridRrfK;
    public static int hybridCandidatePoolSize;
    public static String assistantName;
    public static int maxPendingKnowledgePerPlayer;
    public static String currencyName;
    public static String opPermission;
    public static boolean chatResponseEnabled;
    public static String chatKeywords;
    public static int chatResponseCD;
    public static String chatResponseSuffix;
    public static volatile String language;
    // 公屏问答自动采集
    public static KnowledgeReviewService reviewer;
    public static boolean autoCollectEnabled;
    public static int autoCollectAnswerWindow;
    public static int autoCollectThanksWindow;
    public static int autoCollectMinAnswerLength;
    public static int autoCollectContextMessages = 6;
    public static String autoCollectThanksKeywords;
    public static boolean autoCollectNotifyReviewers;
    // 玩家书本提交的 AI 初审
    public static boolean playerSubmitReviewEnabled;
    // 文档导入
    public static volatile LLMService llm;
    public static int documentImportChunkSize;
    public static int documentImportMaxTokens;
    public static double documentImportTemperature;
    // 图片导入用的视觉模型（为空则不支持图片导入）；复用 llm 的 apiKey/baseUrl
    public static String documentImportVisionModel;
    public static LLMService visionLlm;
    // 网页管理服务
    public static final SkillRegistry webSkills = new SkillRegistry();
    public static int webAiMaxIterations = 20;
    public static volatile String webAiRipgrepExecutable = "rg";
    public static volatile boolean webAiDebug = false;
    public static int webAiRecentMessageGroups = 8;
    public static int webAiSummaryMaxChars = 4000;
    public static boolean webuiEnabled;
    public static String webuiHost;
    public static int webuiPort;
    public static String webuiAuthUsername;
    public static String webuiAuthPasswordHash;
    public static boolean webuiTlsEnabled;
    public static String webuiTlsKeyStore;
    public static String webuiTlsPassword;
    public static String webuiTlsKeyAlias;
    public static int evaluationPassScore;
    public static int evaluationResultRetention;

    static String localizedDefault(String configured, String legacy, String key, Object... arguments) {
        if (configured == null || "@lang".equals(configured) || legacy.equals(configured)) {
            return Lang.get(key, arguments);
        }
        return configured;
    }

    public static String guiTitle() {
        return localizedDefault(config.getString("gui.title"), "ExAI 对话助手", "gui.default-title", assistantName);
    }

    public static boolean containsKeyword(String message, String keywords) {
        if (message == null || keywords == null) return false;
        String text = message.toLowerCase(java.util.Locale.ROOT);
        for (String token : keywords.split(",")) {
            String word = token.trim().toLowerCase(java.util.Locale.ROOT);
            if (word.isEmpty()) continue;
            for (int pos = text.indexOf(word); pos >= 0; pos = text.indexOf(word, pos + 1)) {
                int end = pos + word.length();
                if (pos > 0 && wordChar(word.charAt(0)) && wordChar(text.charAt(pos - 1))) continue;
                if (end < text.length() && wordChar(word.charAt(word.length() - 1)) && wordChar(text.charAt(end))) continue;
                return true;
            }
        }
        return false;
    }

    private static boolean wordChar(char ch) {
        return ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '_';
    }

    public static void loadAll() {
        try {
            synchronized (Config.class) {
                loadConfig();
                config = ExAI.getInstance().getConfig();
                ragAgentPaths = Collections.unmodifiableList(config.getStringList(RAG_AGENT_PATHS));
            }
            language = config.getString("language", "zh_CN");
            Lang.load(language);

            storageType = config.getString("storage.type", "mysql").toLowerCase();
            address = config.getString("storage-data.address");
            database = config.getString("storage-data.database");
            username = config.getString("storage-data.username");
            password = config.getString("storage-data.password");

            if (DataContainer.storage != null) {
                DataContainer.storage.shutdown();
                DataContainer.storage = null;
                DataContainer.sql = null;
            }

            if ("yml".equals(storageType)) {
                DataContainer.storage = new YamlStorage();
                ExAI.getInstance().getLogger().info(Lang.get("log.storage-mode-yml"));
            } else {
                DataContainer.storage = new MysqlStorage();
                ExAI.getInstance().getLogger().info(Lang.get("log.storage-mode-mysql"));
            }
            DataContainer.storage.initialize();
            // 完整重载：让知识库缓存失效，下次读取从当前存储（文件/DB）重新加载
            KnowledgeFileManager.invalidateCache();

            ExAI.getInstance().getCommand("exai").setExecutor(new Commands());
            ExAI.getInstance().getCommand("exai").setTabCompleter(new Commands());
            String apiKey = config.getString("llm.apiKey");
            llmBaseUrl = config.getString("llm.baseUrl");
            llmModel = config.getString("llm.model");
            embeddingBaseUrl = config.getString("embedding.baseUrl", DashScopeEmbedding.DEFAULT_BASE_URL);
            embeddingApiKey = config.getString("embedding.apiKey", "").trim();
            if (embeddingApiKey.isEmpty()) embeddingApiKey = apiKey;
            embeddingModel = config.getString("embedding.model", DashScopeEmbedding.DEFAULT_MODEL);
            embeddingDimensions = config.getInt("embedding.dimensions", DashScopeEmbedding.DEFAULT_DIMENSIONS);
            llmTemperature = config.getDouble("llm.temperature", 0.3);
            chatKeywords = localizedDefault(config.getString("llm.chatKeywords"),
                    "吗,呢,么,嘛,咋,啥,谁,哪,哪里,哪儿,哪个,多少,多久,为何,为啥,为什么,如何,怎么,怎么办,怎么做,怎么用,怎么样,怎么回事,怎么搞,是不是,是否,能不能,可不可以,？,?",
                    "defaults.chat-keywords");
            chatResponseCD = config.getInt("llm.chatResponseCD", 60);
            chatResponseEnabled = config.getBoolean("llm.chatResponseEnabled", true);
            chatResponseSuffix = localizedDefault(config.getString("llm.chatResponseSuffix"),
                    "(可以通过菜单直接与我对话哦~，这个后缀可以修改成任意内容)", "defaults.chat-suffix");
            minSimilarity = config.getDouble("knowledge.minSimilarity", 0.35);
            int configuredMaxDocs = config.getInt("knowledge.maxDocs", 3);
            maxDocs = configuredMaxDocs > 0 ? configuredMaxDocs : 3;
            hybridEmbeddingWeight = validWeight(
                    config.getDouble("knowledge.hybrid.embeddingWeight", 0.5));
            hybridBm25Weight = validWeight(
                    config.getDouble("knowledge.hybrid.bm25Weight", 0.5));
            double hybridWeightTotal = hybridEmbeddingWeight + hybridBm25Weight;
            if (hybridWeightTotal <= 0.0) {
                hybridEmbeddingWeight = 0.5;
                hybridBm25Weight = 0.5;
            } else {
                hybridEmbeddingWeight /= hybridWeightTotal;
                hybridBm25Weight /= hybridWeightTotal;
            }
            int configuredRrfK = config.getInt("knowledge.hybrid.rrfK", 60);
            hybridRrfK = configuredRrfK > 0 ? configuredRrfK : 60;
            int configuredCandidatePool = config.getInt("knowledge.hybrid.candidatePoolSize", 10);
            hybridCandidatePoolSize = Math.max(maxDocs,
                    configuredCandidatePool > 0 ? configuredCandidatePool : 10);
            maxPendingKnowledgePerPlayer = config.getInt("knowledge.maxPendingKnowledgePerPlayer", 30);
            currencyName = localizedDefault(config.getString("knowledge.knowledgeReview.rewards.vault.currencyName"),
                    "微光币", "defaults.currency-name");
            opPermission = config.getString("knowledge.knowledgeReview.opPermission", "exai.op");
            autoCollectEnabled = config.getBoolean("knowledge.autoCollect.enabled", true);
            autoCollectAnswerWindow = config.getInt("knowledge.autoCollect.answerWindowSeconds", 60);
            autoCollectThanksWindow = config.getInt("knowledge.autoCollect.thanksWindowSeconds", 20);
            autoCollectMinAnswerLength = config.getInt("knowledge.autoCollect.minAnswerLength", 4);
            autoCollectContextMessages = Math.max(0, Math.min(20,
                    config.getInt("knowledge.autoCollect.contextMessages", 6)));
            autoCollectThanksKeywords = config.getString("knowledge.autoCollect.thanksKeywords",
                    "谢谢,感谢,thx,thanks,3q,谢了,多谢,懂了,明白了,学到了,解决了,有用");
            autoCollectNotifyReviewers = config.getBoolean("knowledge.autoCollect.notifyReviewers", true);
            playerSubmitReviewEnabled = config.getBoolean("knowledge.playerSubmitReview.enabled", true);
            documentImportChunkSize = config.getInt("knowledge.documentImport.chunkSize", 1500);
            documentImportMaxTokens = config.getInt("knowledge.documentImport.maxTokens", 1500);
            documentImportTemperature = config.getDouble("knowledge.documentImport.temperature", 0.3);
            documentImportVisionModel = config.getString("knowledge.documentImport.visionModel", "").trim();
            assistantName = config.getString("assistant.name", "ExAI");
            webAiMaxIterations = Math.max(1, config.getInt("webui.ai.maxIterations", 20));
            webAiRipgrepExecutable = config.getString("webui.ai.ripgrepExecutable", "rg").trim();
            webAiDebug = config.getBoolean("webui.ai.debug", false);
            webAiRecentMessageGroups = Math.max(1, config.getInt("webui.ai.recentMessageGroups", 8));
            webAiSummaryMaxChars = Math.max(256, config.getInt("webui.ai.summaryMaxChars", 4000));
            webuiEnabled = config.getBoolean("webui.enabled", false);
            webuiHost = config.getString("webui.host", "127.0.0.1").trim();
            if (webuiHost.isEmpty()) {
                webuiHost = "127.0.0.1";
            }
            webuiPort = config.getInt("webui.port", 8080);
            webuiAuthUsername = config.getString("webui.auth.username", "").trim();
            webuiAuthPasswordHash = config.getString("webui.auth.passwordHash", "").trim();
            webuiTlsEnabled = config.getBoolean("webui.tls.enabled", true);
            webuiTlsKeyStore = config.getString("webui.tls.keyStore", "webui.p12").trim();
            webuiTlsPassword = config.getString("webui.tls.password", "");
            webuiTlsKeyAlias = config.getString("webui.tls.keyAlias", "").trim();
            evaluationPassScore = Math.max(0, Math.min(5,
                    config.getInt("evaluation.judge.passScore", 4)));
            evaluationResultRetention = Math.max(1,
                    config.getInt("evaluation.resultRetention", 20));
            // 知识 ID 自动补齐会在异步知识库初始化中使用 LLM，必须先完成服务构造。
            LLMService activeLlm = new LLMService(apiKey, llmBaseUrl, llmModel, llmTemperature);
            llm = activeLlm;
            DashScopeEmbedding embeddingService = new DashScopeEmbedding(
                    embeddingApiKey, embeddingBaseUrl, embeddingModel, embeddingDimensions);
            VectorStore vectorStore = new VectorStore(embeddingService);
            GameDataLoader dataLoader = new GameDataLoader();
            GameKnowledgeBase candidate = new GameKnowledgeBase(
                    vectorStore, embeddingService, dataLoader, minSimilarity, maxDocs,
                    hybridEmbeddingWeight, hybridBm25Weight, hybridRrfK, hybridCandidatePoolSize);
            long buildVersion = KNOWLEDGE_BUILD_VERSION.incrementAndGet();
            if (knowledgeBase == null) knowledgeBase = candidate;
            candidate.initializeKnowledgeBase(() -> {
                if (KNOWLEDGE_BUILD_VERSION.get() == buildVersion) knowledgeBase = candidate;
            });
            visionLlm = documentImportVisionModel.isEmpty()
                    ? null
                    : new LLMService(apiKey, llmBaseUrl, documentImportVisionModel, documentImportTemperature);
            generator = new AnswerGenerator(llm);
            reviewer = new KnowledgeReviewService(llm);
            PlayerListener.registerIfNeeded(ExAI.getInstance());
            webSkills.reload(ExAI.getInstance().getDataFolder().toPath(), ExAI.getInstance().getLogger());
            WebServer.apply();
            if (webuiEnabled && activeLlm.isConfigured()) {
                Bukkit.getScheduler().runTaskAsynchronously(ExAI.getInstance(), () -> {
                    try {
                        activeLlm.lookupContextWindow();
                    } catch (IOException ignored) {
                        // Keep the default character budget if the model catalog is unavailable.
                    }
                });
            }
            ExAI.getInstance().getLogger().info(Lang.get("log.enable-success"));
        } catch (Exception e) {
            ExAI.getInstance().getLogger().info(Lang.get("log.enable-fail"));
            e.printStackTrace();
        }
    }

    public static void loadConfig() {
        ExAI.getInstance().saveDefaultConfig();
        ExAI.getInstance().reloadConfig();
    }

    public static synchronized void updateRagAgentPaths(Collection<String> additions, Predicate<String> remove) throws IOException {
        Path target = ExAI.getInstance().getDataFolder().toPath().resolve("config.yml");
        YamlConfiguration disk = new YamlConfiguration();
        try {
            disk.load(target.toFile());
        } catch (InvalidConfigurationException error) {
            throw new IOException("Cannot update allowlist in malformed config.yml", error);
        }
        List<String> paths = disk.getStringList(RAG_AGENT_PATHS);
        boolean changed = paths.removeIf(value -> remove.test(value.replace('\\', '/')));
        Set<String> existing = new HashSet<>();
        for (String path : paths) existing.add(path.replace('\\', '/'));
        for (String path : additions) {
            if (existing.add(path)) changed |= paths.add(path);
        }
        if (changed) {
            disk.set(RAG_AGENT_PATHS, paths);
            Path temp = Files.createTempFile(target.getParent(), "rag-agent-paths-", ".tmp");
            try {
                disk.save(temp.toFile());
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException error) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        config.set(RAG_AGENT_PATHS, paths);
        ragAgentPaths = Collections.unmodifiableList(new ArrayList<>(paths));
    }

    /**
     * 管理权限判定：OP 始终拥有管理权限，同时兼容权限插件对自定义节点的授权。
     */
    public static boolean hasOpPermission(CommandSender sender) {
        return sender.isOp() || sender.hasPermission(opPermission);
    }

    public static boolean isLlmConfigured() {
        return llm != null && llm.isConfigured();
    }

    private static double validWeight(double weight) {
        return Double.isNaN(weight) || Double.isInfinite(weight) || weight < 0.0 ? 0.0 : weight;
    }

    public static void reloadKnowledgeBaseOnly() {
        try {
            String apiKey = config.getString("llm.apiKey");
            String baseUrl = config.getString("embedding.baseUrl", DashScopeEmbedding.DEFAULT_BASE_URL);
            String embeddingKey = config.getString("embedding.apiKey", "").trim();
            if (embeddingKey.isEmpty()) embeddingKey = apiKey;
            String model = config.getString("embedding.model", DashScopeEmbedding.DEFAULT_MODEL);
            int dimensions = config.getInt("embedding.dimensions", DashScopeEmbedding.DEFAULT_DIMENSIONS);
            DashScopeEmbedding embeddingService = new DashScopeEmbedding(embeddingKey, baseUrl, model, dimensions);
            VectorStore vectorStore = new VectorStore(embeddingService);
            GameDataLoader dataLoader = new GameDataLoader();
            GameKnowledgeBase candidate = new GameKnowledgeBase(
                    vectorStore, embeddingService, dataLoader, minSimilarity, maxDocs,
                    hybridEmbeddingWeight, hybridBm25Weight, hybridRrfK, hybridCandidatePoolSize);
            long buildVersion = KNOWLEDGE_BUILD_VERSION.incrementAndGet();
            if (knowledgeBase == null) knowledgeBase = candidate;
            candidate.initializeKnowledgeBase(() -> {
                if (KNOWLEDGE_BUILD_VERSION.get() == buildVersion) knowledgeBase = candidate;
            });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static YamlConfiguration loadConfigYaml(JavaPlugin plugin, String name) {
        File file = new File(plugin.getDataFolder(), name + ".yml");

        if (!file.exists()) {
            plugin.saveResource(name + ".yml", false);
        }

        return YamlConfiguration.loadConfiguration(file);
    }
}
