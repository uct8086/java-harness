package uct8086.ai.core.tools;

import uct8086.ai.common.model.ToolExecutionContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Central path-boundary guard for file tools ({@code read_file}, {@code write_file},
 * {@code glob}, {@code grep}).
 *
 * <p>Rules:
 * <ul>
 *   <li>the working directory must be configured, exist and be a directory; its real
 *       (symlink-resolved) path is the boundary;</li>
 *   <li>relative and absolute targets are both allowed only when the resolved target
 *       stays inside the working directory;</li>
 *   <li>{@code ..} may never step above the working directory;</li>
 *   <li>symbolic links (including dangling links and links in parent directories) are
 *       resolved and rejected when they point outside the boundary;</li>
 *   <li>non-existing targets (writes) are validated through their nearest existing
 *       ancestor's real path.</li>
 * </ul>
 */
public final class WorkspacePathGuard {

    private static final int MAX_SYMLINK_DEPTH = 16;

    private WorkspacePathGuard() {
    }

    /** Resolve and validate the configured working directory (its real path). */
    public static Path workspaceRoot(ToolExecutionContext context) {
        if (context == null || context.workingDirectory() == null) {
            throw new WorkspaceBoundaryException("Working directory is not configured");
        }
        Path absolute = context.workingDirectory().toAbsolutePath().normalize();
        if (!Files.exists(absolute)) {
            throw new WorkspaceBoundaryException("Working directory does not exist: " + absolute);
        }
        if (!Files.isDirectory(absolute)) {
            throw new WorkspaceBoundaryException("Working directory is not a directory: " + absolute);
        }
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            throw new WorkspaceBoundaryException("Unable to resolve working directory: " + e.getMessage());
        }
    }

    /**
     * Resolve a user/model supplied path against the workspace and guarantee the
     * resulting target (or its nearest existing ancestor) is inside the workspace.
     *
     * @return the normalized safe path (real path when the target exists)
     * @throws WorkspaceBoundaryException when the path is invalid or escapes the workspace
     */
    public static Path resolve(String rawPath, ToolExecutionContext context) {
        Path base = workspaceRoot(context);
        return resolveAgainst(base, rawPath);
    }

    public static Path resolveAgainst(Path base, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new WorkspaceBoundaryException("Path must not be blank");
        }
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c == '\0' || (c < 0x20 && c != '\t')) {
                throw new WorkspaceBoundaryException("Invalid path: contains control characters");
            }
        }
        Path raw;
        try {
            raw = Path.of(rawPath.trim());
        } catch (InvalidPathException e) {
            throw new WorkspaceBoundaryException("Invalid path: " + rawPath);
        }
        Path resolved;
        if (raw.isAbsolute()) {
            List<String> comps = components(raw);
            Path root = raw.getRoot();
            resolved = resolveComponents(base, root != null ? root : base.getRoot(),
                    comps, 0, false);
        } else {
            resolved = resolveComponents(base, base, components(raw), 0, true);
        }
        return validateFinal(base, resolved, 0);
    }

    /**
     * Re-validate an existing path (e.g. a parent directory created for a write) after
     * filesystem changes: its real path must still be inside {@code baseReal}.
     */
    public static Path assertRealPathInside(Path baseReal, Path path) {
        if (path == null) {
            throw new WorkspaceBoundaryException("Path must not be blank");
        }
        try {
            Path real = path.toRealPath();
            if (!real.startsWith(baseReal)) {
                throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
            }
            return real;
        } catch (IOException e) {
            throw new WorkspaceBoundaryException("Unable to resolve path: " + e.getMessage());
        }
    }

    private static Path resolveComponents(Path base, Path start, List<String> comps,
                                          int depth, boolean relativeToBase) {
        if (depth > MAX_SYMLINK_DEPTH) {
            throw new WorkspaceBoundaryException("Too many symbolic links while resolving path");
        }
        Path current = start;
        for (int i = 0; i < comps.size(); i++) {
            String comp = comps.get(i);
            if (comp.isEmpty() || ".".equals(comp)) {
                continue;
            }
            if ("..".equals(comp)) {
                Path parent = current.getParent();
                if (parent == null) {
                    throw new WorkspaceBoundaryException("Path escapes working directory");
                }
                current = parent;
                if (relativeToBase && !current.startsWith(base)) {
                    throw new WorkspaceBoundaryException("Path escapes working directory via '..'");
                }
                continue;
            }
            Path next = current.resolve(comp);
            if (Files.isSymbolicLink(next)) {
                Path link;
                try {
                    link = Files.readSymbolicLink(next);
                } catch (IOException e) {
                    throw new WorkspaceBoundaryException("Unable to read symbolic link: " + next);
                }
                Path linkTarget = link.isAbsolute()
                        ? link
                        : (next.getParent() != null ? next.getParent().resolve(link) : link);
                Path targetRoot = linkTarget.getRoot();
                if (targetRoot == null) {
                    throw new WorkspaceBoundaryException("Unable to resolve symbolic link target: " + next);
                }
                current = resolveComponents(base, targetRoot, components(linkTarget), depth + 1, false);
                continue;
            }
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                current = next;
                continue;
            }
            // Remaining components do not exist yet: apply them lexically from current.
            for (int j = i; j < comps.size(); j++) {
                String rest = comps.get(j);
                if (rest.isEmpty() || ".".equals(rest)) {
                    continue;
                }
                if ("..".equals(rest)) {
                    Path parent = current.getParent();
                    if (parent == null) {
                        throw new WorkspaceBoundaryException("Path escapes working directory");
                    }
                    current = parent;
                    if (relativeToBase && !current.startsWith(base)) {
                        throw new WorkspaceBoundaryException("Path escapes working directory via '..'");
                    }
                } else {
                    current = current.resolve(rest);
                }
            }
            return current.normalize();
        }
        return current.normalize();
    }

    private static Path validateFinal(Path base, Path path, int depth) {
        if (depth > MAX_SYMLINK_DEPTH) {
            throw new WorkspaceBoundaryException("Too many symbolic links while resolving path");
        }
        Path normalized = path.normalize();
        if (Files.isSymbolicLink(normalized)) {
            try {
                Path link = Files.readSymbolicLink(normalized);
                Path target = link.isAbsolute() || normalized.getParent() == null
                        ? link : normalized.getParent().resolve(link);
                if (!target.isAbsolute()) {
                    throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
                }
                Path resolvedTarget = validateFinal(base, resolveComponents(base, target.getRoot(),
                        components(target), depth + 1, false), depth + 1);
                if (!resolvedTarget.startsWith(base)) {
                    throw new WorkspaceBoundaryException("Path escapes working directory via symbolic link: " + path);
                }
                return resolvedTarget;
            } catch (IOException e) {
                throw new WorkspaceBoundaryException("Unable to read symbolic link: " + normalized);
            }
        }
        if (!normalized.startsWith(base)) {
            throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
        }
        if (Files.exists(normalized)) {
            try {
                Path real = normalized.toRealPath();
                if (!real.startsWith(base)) {
                    throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
                }
                return real;
            } catch (IOException e) {
                throw new WorkspaceBoundaryException("Unable to resolve path: " + e.getMessage());
            }
        }
        // Non-existing target: validate through the nearest existing ancestor.
        Path ancestor = normalized;
        List<Path> missing = new ArrayList<>();
        while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            Path name = ancestor.getFileName();
            if (name == null) {
                break;
            }
            missing.add(0, name);
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
        }
        Path realAncestor;
        if (Files.isSymbolicLink(ancestor)) {
            realAncestor = validateFinal(base, ancestor, depth + 1);
        } else {
            try {
                realAncestor = ancestor.toRealPath();
            } catch (IOException e) {
                throw new WorkspaceBoundaryException("Unable to resolve path ancestor: " + e.getMessage());
            }
            if (!realAncestor.startsWith(base)) {
                throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
            }
        }
        Path result = realAncestor;
        for (Path part : missing) {
            result = result.resolve(part.toString());
        }
        result = result.normalize();
        if (!result.startsWith(base)) {
            throw new WorkspaceBoundaryException("Path escapes working directory: " + path);
        }
        return result;
    }

    /** Components of a path excluding its root (works for Windows drive/UNC roots). */
    private static List<String> components(Path path) {
        List<String> comps = new ArrayList<>();
        Path root = path.getRoot();
        Path relative = root != null ? root.relativize(path) : path;
        for (Path part : relative) {
            comps.add(part.toString());
        }
        return comps;
    }
}
