package com.exai.generators;

import com.exai.config.Config;
import com.exai.entity.Answer;
import com.exai.entity.AnswerMethod;
import com.exai.entity.GameDocument;
import com.exai.entity.PlayerQuestion;
import com.exai.entity.RagStatus;
import com.exai.entity.RetrievedDocument;
import com.exai.i18n.Lang;
import com.exai.manager.GameKnowledgeBase;
import com.exai.service.LLMService;
import com.exai.service.QuestionTrace;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class AgenticRagRoutingTest {
    private final GameKnowledgeBase previous = Config.knowledgeBase;
    private final List<String> previousPaths = Config.ragAgentPaths;
    private final PlayerQuestion question = new PlayerQuestion("佣兵在哪里设置？");

    @Before public void enableAgent() { Config.ragAgentPaths = Collections.singletonList("Example/settings.yml"); }

    @After public void restore() {
        Config.knowledgeBase = previous;
        Config.ragAgentPaths = previousPaths;
    }

    @Test public void routesAnEmptyOrExplicitlyInsufficientRetrievalToTheAgent() {
        for (boolean hasDocument : new boolean[]{false, true}) {
            Config.knowledgeBase = knowledge(true, hasDocument);
            Model model = new Model("{\"answerable\":false}");
            Generator generator = new Generator(model);
            AtomicInteger notifications = new AtomicInteger();
            assertEquals("只读配置资料", generator.generateAnswer(question, false, () -> {
                assertEquals(1, model.judgeCalls);
                notifications.incrementAndGet();
            }).getAnswer());
            assertEquals(1, generator.agentCalls);
            assertEquals(1, notifications.get());
            assertEquals(0, model.answerCalls);
        }
    }

    @Test public void completedRagRefusalTriggersAgentButModelErrorDoesNot() {
        Config.knowledgeBase = knowledge(true, true);
        Model model = new Model("{\"answerable\":true,\"evidence\":\"佣兵配置文档\"}");
        model.ragReply = Lang.get("prompt.no-answer-marker").split(",")[0].trim();
        Generator generator = new Generator(model);
        AtomicInteger notifications = new AtomicInteger();
        assertEquals("只读配置资料", generator.generateBrodcastAnswer(question, false, () -> {
            assertEquals(1, model.answerCalls);
            notifications.incrementAndGet();
        }).getAnswer());
        assertEquals(1, notifications.get());

        model.ragReply = Lang.get("service.llm.error");
        assertEquals(RagStatus.MODEL_ERROR,
                generator.generateAnswer(question, false, notifications::incrementAndGet).getStatus());
        assertEquals(1, notifications.get());
        assertEquals(1, generator.agentCalls);
    }

    @Test public void emptyResultsRequireAnExplicitModelRefusalAndAnAvailableAllowlist() {
        Config.knowledgeBase = knowledge(true, false);
        Model invalid = new Model("invalid response");
        Generator generator = new Generator(invalid);
        assertEquals(RagStatus.NO_DOCUMENT, generator.generateAnswer(question, false).getStatus());
        assertEquals(1, invalid.judgeCalls);
        assertEquals(0, generator.agentCalls);

        Config.ragAgentPaths = Collections.emptyList();
        generator.generateAnswer(question, false);
        assertEquals(1, invalid.judgeCalls);
        assertEquals(0, generator.agentCalls);
    }

    @Test public void keepsSupportedQuestionsAndOfflineEvaluationOnTraditionalRag() {
        Config.knowledgeBase = knowledge(true, true);
        Model model = new Model("{\"answerable\":true,\"evidence\":\"佣兵配置文档\"}");
        Generator generator = new Generator(model);
        assertEquals("知识库答案", generator.generateBrodcastAnswer(question, false).getAnswer());
        assertEquals(1, model.answerCalls);
        assertEquals(RagStatus.NO_DOCUMENT,
                generator.generateRagAnswer(question, false, false, knowledge(true, false)).getAnswer().getStatus());
        assertEquals(0, generator.agentCalls);
    }

    @Test public void readinessAndMalformedModelRepliesDoNotTriggerFallback() {
        Model model = new Model("{\"answerable\":\"false\"}");
        Generator generator = new Generator(model);
        Config.knowledgeBase = knowledge(false, false);
        assertEquals(RagStatus.NO_DOCUMENT, generator.generateAnswer(question, false).getStatus());
        Config.knowledgeBase = knowledge(true, true);
        assertEquals(RagStatus.MODEL_REFUSED, generator.generateAnswer(question, false).getStatus());
        assertEquals(0, generator.agentCalls);
    }

    @Test public void recordsTheRouteSeparatelyFromTheAnswerStatus() {
        Config.knowledgeBase = knowledge(true, true);
        Generator generator = new Generator(new Model("{\"answerable\":false}"));
        assertEquals(AnswerMethod.AGENT, generator.generateAnswer(question, false).getAnswerMethod());
        generator.failAgent = true;
        Answer failed = generator.generateBrodcastAnswer(question, false);
        assertEquals(AnswerMethod.AGENT_FAILED, failed.getAnswerMethod());
        assertEquals(RagStatus.MODEL_REFUSED, failed.getStatus());
        Config.ragAgentPaths = Collections.emptyList();
        assertEquals(AnswerMethod.RAG, generator.generateAnswer(question, false).getAnswerMethod());
        assertEquals(AnswerMethod.UNKNOWN, AnswerMethod.fromString(null));
        assertEquals(AnswerMethod.UNKNOWN, AnswerMethod.fromString("legacy"));
    }

    private static GameKnowledgeBase knowledge(boolean ready, boolean hasDocument) {
        return new GameKnowledgeBase(null, null, null, 0.35, 3) {
            @Override public boolean isReady() { return ready; }

            @Override public List<RetrievedDocument> retrieveRelevantWithScores(String query, String context) {
                return hasDocument ? Collections.singletonList(new RetrievedDocument(
                        new GameDocument("example", "佣兵配置文档", "plugin", null), 1.0, 1)) : Collections.emptyList();
            }
        };
    }

    private static final class Model extends LLMService {
        private final String answerability;
        private int judgeCalls;
        private int answerCalls;
        private String ragReply = "知识库答案";

        Model(String answerability) { super("test-key", "http://unused", "test", 0); this.answerability = answerability; }
        @Override public String complete(String prompt, double temperature, int maxTokens) { judgeCalls++; return answerability; }
        @Override public String generateResponse(String prompt) { answerCalls++; return ragReply; }
    }

    private static final class Generator extends AnswerGenerator {
        private int agentCalls;
        private boolean failAgent;

        Generator(LLMService model) { super(model); }

        @Override Answer agentAnswer(PlayerQuestion player, Boolean format, QuestionTrace trace) {
            agentCalls++;
            if (failAgent) return null;
            trace.event("agent_started");
            Answer result = new Answer();
            result.setStatus(RagStatus.ANSWERED);
            result.setAnswer("只读配置资料");
            return result;
        }
    }
}
