package com.exai.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Optional path-only prefilter for literal YAML searches. */
final class RipgrepSearch {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final int MAX_OUTPUT_BYTES = 512 * 1024;
    private static final int MAX_EXPLICIT_PATH_CHARS = 12_000;

    private RipgrepSearch() {}

    /** Returns null when Java needs to perform the full scan. */
    static Set<Path> candidates(Path scope, String executable, List<String> terms, boolean caseSensitive)
            throws InterruptedIOException {
        return candidates(scope, executable, terms, caseSensitive, null, Long.MAX_VALUE);
    }

    static Set<Path> candidates(Path scope, String executable, List<String> terms, boolean caseSensitive,
                                Set<Path> files, long deadline) throws InterruptedIOException {
        if (executable == null || executable.trim().isEmpty() || terms.isEmpty()) return null;
        List<String> command = new ArrayList<>(Arrays.asList(executable, "--no-config", "--files-with-matches", "--null",
                "--fixed-strings", "--color", "never", "--text", "--hidden", "--no-ignore", "--no-follow",
                "--iglob", "*.yml", "--iglob", "*.yaml"));
        command.add(caseSensitive ? "--case-sensitive" : "--ignore-case");
        for (String term : terms) {
            if (term.indexOf('\0') >= 0) return null;
            command.add("-e");
            command.add(term);
        }
        command.add("--");
        if (files == null) {
            command.add(".");
        } else {
            if (files.isEmpty()) return null;
            int pathChars = 0;
            for (Path file : files) {
                String relative = scope.relativize(file).toString();
                pathChars += relative.length() + 5;
                if (pathChars > MAX_EXPLICIT_PATH_CHARS) return null;
                command.add("./" + relative);
            }
        }
        deadline = Math.min(deadline, System.nanoTime() + TIMEOUT_NANOS);
        if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) return null;

        Process process;
        try {
            process = new ProcessBuilder(command).directory(scope.toFile()).redirectErrorStream(true).start();
        } catch (IOException | SecurityException error) {
            return null;
        }
        FutureTask<byte[]> capture = new FutureTask<>(() -> readOutput(process.getInputStream()));
        Thread reader = new Thread(capture, "ExAI-ripgrep-output");
        reader.setDaemon(true);
        try {
            reader.start();
            byte[] output = capture.get(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (!process.waitFor(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) return null;
            int status = process.exitValue();
            if (status == 1 && output.length == 0) return new HashSet<>();
            if (status != 0 || output.length == 0 || output[output.length - 1] != 0) return null;
            Set<Path> matches = decodePaths(scope, output);
            return matches == null || (files != null && !files.containsAll(matches)) ? null : matches;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Configuration search interrupted");
        } catch (ExecutionException | TimeoutException | IOException | IllegalArgumentException | SecurityException error) {
            return null;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            capture.cancel(true);
        }
    }

    private static byte[] readOutput(InputStream stdout) throws IOException {
        try (InputStream input = stdout; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (output.size() + count > MAX_OUTPUT_BYTES) throw new IOException("Too many candidate paths");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static Set<Path> decodePaths(Path scope, byte[] output) throws IOException {
        String files = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output)).toString();
        Set<Path> result = new HashSet<>();
        int start = 0;
        for (int end = files.indexOf('\0'); end >= 0; end = files.indexOf('\0', start)) {
            Path path = Paths.get(files.substring(start, end));
            Path candidate = scope.resolve(path).normalize();
            if (path.isAbsolute() || candidate.equals(scope) || !candidate.startsWith(scope)
                    || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return null;
            result.add(candidate);
            start = end + 1;
        }
        return result;
    }
}
