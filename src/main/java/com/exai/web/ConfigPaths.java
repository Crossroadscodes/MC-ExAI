package com.exai.web;

import com.exai.i18n.Lang;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;

final class ConfigPaths {
    private ConfigPaths() {}

    enum Reason { SCOPE_MISMATCH, OUTSIDE_PLUGINS }

    static final class Violation extends SecurityException {
        final Reason reason;

        Violation(Reason reason) {
            super(reason == Reason.SCOPE_MISMATCH
                    ? Lang.text("file 不在指定 directory 内；file 始终相对 plugins/，不是相对 directory。请修正路径参数，这不表示文件读取权限不足。", "file is outside directory. Resolve file relative to plugins/, not directory. Correct the arguments before retrying.")
                    : Lang.text("路径或链接目标超出允许访问的 plugins/ 根目录，已拒绝访问。", "Access denied. The path or link target is outside plugins/."));
            this.reason = reason;
        }
    }

    static void requireInsideRoot(Path root, Path target) throws IOException {
        if (!target.startsWith(root) || !target.toFile().getCanonicalFile().toPath().startsWith(root)) {
            throw new Violation(Reason.OUTSIDE_PLUGINS);
        }
    }

    static File searchScope(File root, String directory, String file) throws IOException {
        Path base = root.getCanonicalFile().toPath();
        Path scope = base.resolve(directory.replace('\\', '/')).normalize();
        requireInsideRoot(base, scope);
        if (file.isEmpty()) return scope.toFile();
        Path selected = base.resolve(file.replace('\\', '/')).normalize();
        requireInsideRoot(base, selected);
        if (!selected.startsWith(scope)
                || !selected.toFile().getCanonicalFile().toPath().startsWith(scope.toFile().getCanonicalFile().toPath())) {
            throw new Violation(Reason.SCOPE_MISMATCH);
        }
        return selected.toFile();
    }
}
