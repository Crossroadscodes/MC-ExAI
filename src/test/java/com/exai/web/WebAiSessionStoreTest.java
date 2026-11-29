package com.exai.web;

import com.exai.service.ToolConversation;
import com.google.gson.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class WebAiSessionStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private File root;
    @Before public void setup() { root = temp.getRoot(); WebAiSessionStore.useDirectory(root); }
    @After public void teardown() { WebAiSessionStore.useDirectory(null); }
    private Path file(String id) { return new File(root, "web-ai-sessions/" + id + ".json").toPath(); }
    private void append(String id, String user, String assistant) {
        long turn = WebAiSessionStore.beginTurn(id);
        WebAiSessionStore.appendExchange(id, turn, user, assistant);
    }

    @Test public void deletionRemovesOnlyTheSelectedSessionAndAllRecoveryArtifacts() throws Exception {
        append("one", "private request", "answer"); append("one", "second", "answer");
        append("two", "other request", "answer");
        byte[] other = Files.readAllBytes(file("two"));
        for (String suffix : new String[]{".tmp", ".bak.tmp", ".corrupt"}) {
            Files.write(file("one").resolveSibling("one.json" + suffix), "private artifact".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(WebAiSessionStore.DeleteStatus.DELETED, WebCli.deleteSession("one"));
        for (String suffix : new String[]{"", ".bak", ".tmp", ".bak.tmp", ".corrupt"}) {
            assertFalse(Files.exists(file("one").resolveSibling("one.json" + suffix)));
        }
        assertArrayEquals(other, Files.readAllBytes(file("two")));
        WebAiSessionStore.useDirectory(root);
        assertEquals(1, WebAiSessionStore.listSessions().size());
        assertEquals("two", WebAiSessionStore.listSessions().get(0).get("id"));
        assertEquals(WebAiSessionStore.DeleteStatus.NOT_FOUND, WebCli.deleteSession("one"));
    }

    @Test public void runningSessionCannotBeDeletedEvenByTheLockOwner() throws Exception {
        append("one", "request", "answer");
        assertTrue(WebAiSessionStore.acquire("one"));
        try {
            assertEquals(WebAiSessionStore.DeleteStatus.BUSY, WebCli.deleteSession("one"));
            assertTrue(Files.exists(file("one")));
            assertEquals(1, WebAiSessionStore.size("one"));
        } finally { WebAiSessionStore.release("one"); }
        assertEquals(WebAiSessionStore.DeleteStatus.DELETED, WebCli.deleteSession("one"));
    }

    @Test public void invalidAndMissingDeletionIdsNeverCreateConversations() {
        for (String id : new String[]{null, "", "../escape", "one/two", " one", "one.json"}) {
            try { WebCli.deleteSession(id); fail(); } catch (IllegalArgumentException expected) { }
        }
        assertEquals(WebAiSessionStore.DeleteStatus.NOT_FOUND, WebCli.deleteSession("missing"));
        assertTrue(WebAiSessionStore.listSessions().isEmpty());
        assertFalse(Files.exists(file("missing")));
    }

    @Test public void corruptSessionCanBeDeletedAndItsBrokenMarkerIsRemoved() throws Exception {
        append("one", "request", "answer");
        Files.write(file("one"), "bad".getBytes(StandardCharsets.UTF_8));
        Files.write(AtomicJsonFile.backup(file("one")), "bad".getBytes(StandardCharsets.UTF_8));
        WebAiSessionStore.useDirectory(root);
        assertEquals(WebAiSessionStore.DeleteStatus.DELETED, WebCli.deleteSession("one"));
        assertEquals(0, WebAiSessionStore.size("one"));
        WebAiSessionStore.useDirectory(root);
        assertTrue(WebAiSessionStore.listSessions().isEmpty());
    }

    @Test public void deletionFailureRetainsMemoryAndPrimaryUntilExplicitRetry() throws Exception {
        append("one", "request", "answer");
        Path obstruction = file("one").resolveSibling("one.json.tmp");
        Files.createDirectory(obstruction);
        Path child = obstruction.resolve("blocked"); Files.write(child, new byte[]{1});
        try { WebCli.deleteSession("one"); fail(); } catch (IllegalStateException expected) { }
        assertEquals(1, WebAiSessionStore.size("one"));
        assertTrue(Files.exists(file("one")));
        Files.delete(child); Files.delete(obstruction);
        assertEquals(WebAiSessionStore.DeleteStatus.DELETED, WebCli.deleteSession("one"));
    }

    @Test public void deletionCancelsOnlyPendingChangesForThatConversation() throws Exception {
        append("one", "request", "answer");
        java.lang.reflect.Field field = PluginConfigTool.class.getDeclaredField("PENDING"); field.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> pending = (Map<String, Object>) field.get(null);
        java.lang.reflect.Constructor<?> constructor = Class.forName("com.exai.web.PluginConfigTool$PendingChange").getDeclaredConstructor(
                String.class, String.class, String.class, Object.class, boolean.class, boolean.class, JsonElement.class,
                String.class, String.class, String.class, String.class, String.class, String.class, long.class);
        constructor.setAccessible(true);
        String removedId = "delete-test-one";
        String keptId = "delete-test-two";
        pending.put(removedId, constructor.newInstance(removedId, "Example/config.yml", "enabled", true, false, false, JsonNull.INSTANCE, "old", "new", "old", "new", "reason", "one", 1L));
        pending.put(keptId, constructor.newInstance(keptId, "Example/config.yml", "enabled", true, false, false, JsonNull.INSTANCE, "old", "new", "old", "new", "reason", "two", 1L));
        try {
            assertEquals(WebAiSessionStore.DeleteStatus.DELETED, WebCli.deleteSession("one"));
            assertFalse(pending.containsKey(removedId));
            assertTrue(pending.containsKey(keptId));
        } finally { pending.remove(removedId); pending.remove(keptId); }
    }

    @Test public void fullTranscriptAndExecutionSurviveRestart() {
        char[] chars = new char[9000]; java.util.Arrays.fill(chars, 'x');
        String content = new String(chars);
        append("one", content, content);
        ToolConversation state = WebAiSessionStore.execution("one");
        state.status = "RUNNING"; state.taskId = "task"; state.turnId = 1;
        state.addText("user", content); WebAiSessionStore.checkpoint("one");
        WebAiSessionStore.useDirectory(root);
        assertEquals("INTERRUPTED", WebAiSessionStore.execution("one").status);
        assertEquals(content, WebAiSessionStore.execution("one").messages.get(0).getAsJsonObject().get("content").getAsString());
        List<?> messages = (List<?>) WebAiSessionStore.transcript("one").get("messages");
        assertEquals(content, ((Map<?, ?>) messages.get(0)).get("content"));
    }

    @Test public void corruptedPrimaryRestoresBackupAndPreservesCorruptEvidence() throws Exception {
        append("one", "first", "answer");
        append("one", "second", "answer");
        Files.write(file("one"), "{".getBytes(StandardCharsets.UTF_8));
        WebAiSessionStore.useDirectory(root);
        assertEquals(1, WebAiSessionStore.size("one"));
        WebAiSessionStore.checkpoint("one");
        assertTrue(Files.exists(file("one").resolveSibling("one.json.corrupt")));
        assertEquals(1, WebAiSessionStore.size("one"));
    }

    @Test public void bothCorruptFilesAreNotOverwritten() throws Exception {
        append("one", "first", "answer"); append("one", "second", "answer");
        Files.write(file("one"), "bad".getBytes(StandardCharsets.UTF_8));
        Files.write(AtomicJsonFile.backup(file("one")), "bad".getBytes(StandardCharsets.UTF_8));
        WebAiSessionStore.useDirectory(root);
        try { WebAiSessionStore.ensure("one"); fail(); } catch (IllegalStateException expected) { }
        assertEquals("bad", new String(Files.readAllBytes(file("one")), StandardCharsets.UTF_8));
    }

    @Test public void migrationIsIdempotentAndResetDoesNotReimportLegacy() throws Exception {
        JsonObject session = new JsonObject(); session.addProperty("id", "legacy");
        session.addProperty("lastConversation", System.currentTimeMillis());
        session.addProperty("lastAccess", System.currentTimeMillis());
        JsonArray messages = new JsonArray();
        for (String role : new String[]{"user", "assistant"}) {
            JsonObject m = new JsonObject(); m.addProperty("role", role); m.addProperty("content", role);
            m.addProperty("turnId", 7); messages.add(m);
        }
        session.add("messages", messages); JsonArray sessions = new JsonArray(); sessions.add(session);
        JsonObject legacy = new JsonObject(); legacy.add("sessions", sessions);
        Files.write(new File(root, "web-ai-sessions.json").toPath(), legacy.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(1, WebAiSessionStore.size("legacy"));
        assertEquals(2, WebAiSessionStore.execution("legacy").messages.size());
        WebAiSessionStore.useDirectory(root);
        assertEquals(1, WebAiSessionStore.size("legacy"));
        WebAiSessionStore.clearAll(); WebAiSessionStore.useDirectory(root);
        assertEquals(0, WebAiSessionStore.size("legacy"));
    }

    @Test public void rewindInvalidatesSummaryAndRemovesFutureLedger() {
        append("one", "first", "answer"); append("one", "second", "answer");
        ToolConversation state = WebAiSessionStore.execution("one");
        state.turnId = 1; state.addText("user", "first");
        state.turnId = 2; state.addText("user", "second");
        state.summary = "future secret"; state.summaryThrough = 2; state.status = "PAUSED";
        WebAiSessionStore.checkpoint("one");
        assertTrue(WebAiSessionStore.rewindFrom("one", 2).isOk());
        ToolConversation remaining = WebAiSessionStore.execution("one");
        assertEquals(1, remaining.messages.size()); assertEquals("", remaining.summary);
        assertFalse(remaining.canContinue());
    }

    @Test public void writeFailureRetainsMemoryAndDoesNotTouchOtherSessions() throws Exception {
        append("one", "first", "answer"); append("two", "other", "answer");
        byte[] other = Files.readAllBytes(file("two"));
        Path obstruction = file("one").resolveSibling("one.json.tmp");
        Files.createDirectory(obstruction);
        try { append("one", "unsaved", "answer"); fail(); } catch (IllegalStateException expected) { }
        assertEquals(2, WebAiSessionStore.size("one"));
        assertArrayEquals(other, Files.readAllBytes(file("two")));
        Files.delete(obstruction); WebAiSessionStore.checkpoint("one");
        WebAiSessionStore.useDirectory(root); assertEquals(2, WebAiSessionStore.size("one"));
    }

    @Test public void busySessionsRejectDuplicateRequests() {
        assertTrue(WebAiSessionStore.acquire("one"));
        assertFalse(WebAiSessionStore.acquire("one"));
        assertEquals(false, WebCli.exec("/reset", "", "one").get("ok"));
        WebAiSessionStore.release("one");
        assertTrue(WebAiSessionStore.acquire("one")); WebAiSessionStore.release("one");
    }

    @Test public void expiryRemovesPrimaryBackupAndDoesNotReturnAfterRestart() throws Exception {
        append("expired", "old", "answer"); append("expired", "old again", "answer");
        JsonObject snapshot = JsonParser.parseString(new String(Files.readAllBytes(file("expired")), StandardCharsets.UTF_8)).getAsJsonObject();
        snapshot.addProperty("lastConversation", System.currentTimeMillis() - 31L * 24 * 60 * 60 * 1000);
        Files.write(file("expired"), snapshot.toString().getBytes(StandardCharsets.UTF_8));
        WebAiSessionStore.useDirectory(root);
        assertTrue(WebAiSessionStore.listSessions().isEmpty());
        assertFalse(Files.exists(file("expired"))); assertFalse(Files.exists(AtomicJsonFile.backup(file("expired"))));
        WebAiSessionStore.useDirectory(root); assertEquals(0, WebAiSessionStore.size("expired"));
    }

    @Test public void resetBackupCannotRestoreClearedMemory() throws Exception {
        append("one", "old", "answer"); WebAiSessionStore.reset("one");
        Files.write(file("one"), "corrupt".getBytes(StandardCharsets.UTF_8));
        WebAiSessionStore.useDirectory(root); assertEquals(0, WebAiSessionStore.size("one"));
        assertEquals(0, WebAiSessionStore.execution("one").messages.size());
    }

    @Test public void migrationIsAValidSessionName() {
        append("migration", "request", "answer");
        WebAiSessionStore.useDirectory(root); assertEquals(1, WebAiSessionStore.size("migration"));
    }

    @Test public void finalResponseCheckpointRecoversEvenBeforeTranscriptWasUpdated() {
        append("one", "task", "任务执行中，进度将逐步保存。");
        ToolConversation task = WebAiSessionStore.execution("one");
        task.turnId = 1; task.status = "RUNNING";
        task.addText("user", "task"); task.addText("assistant", "completed answer");
        WebAiSessionStore.checkpoint("one"); WebAiSessionStore.useDirectory(root);
        assertEquals("COMPLETED", WebAiSessionStore.execution("one").status);
        List<?> messages = (List<?>) WebAiSessionStore.transcript("one").get("messages");
        assertEquals("completed answer", ((Map<?, ?>) messages.get(1)).get("content"));
    }
}
