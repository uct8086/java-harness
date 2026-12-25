package uct8086.ai.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Validates sandbox working directories: must exist, be a directory, and never be the
 * filesystem root, the user home directory, or a host system directory. The validated
 * value is the real (symlink-resolved) path, which is also what gets mounted into a
 * docker container.
 */
public final class SandboxPaths {

    private static final List<String> UNIX_DANGEROUS_EXACT = List.of(
            "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib64", "/var", "/boot",
            "/root", "/opt", "/home", "/tmp");

    private static final List<String> UNIX_DANGEROUS_PREFIXES = List.of(
            "/proc", "/sys", "/dev");

    private SandboxPaths() {
    }

    public static Path validateWorkingDirectory(Path workingDirectory) {
        if (workingDirectory == null) {
            throw new SandboxException("Working directory is not configured");
        }
        Path absolute = workingDirectory.toAbsolutePath().normalize();
        if (!Files.exists(absolute)) {
            throw new SandboxException("Working directory does not exist: " + absolute);
        }
        if (!Files.isDirectory(absolute)) {
            throw new SandboxException("Working directory is not a directory: " + absolute);
        }
        Path real;
        try {
            real = absolute.toRealPath();
        } catch (IOException e) {
            throw new SandboxException("Unable to resolve working directory: " + e.getMessage());
        }
        if (isDangerousDirectory(real)) {
            throw new SandboxException(
                    "Refusing to run in a dangerous working directory (root/home/system): " + real);
        }
        return real;
    }

    public static boolean isDangerousDirectory(Path realPath) {
        if (realPath == null) {
            return true;
        }
        Path normalized = realPath.toAbsolutePath().normalize();
        if (normalized.getParent() == null) {
            // Filesystem root (e.g. "/" or "C:\").
            return true;
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            try {
                Path homeReal = Path.of(home).toAbsolutePath().normalize();
                if (Files.exists(homeReal)) {
                    homeReal = homeReal.toRealPath();
                }
                if (normalized.equals(homeReal)) {
                    return true;
                }
            } catch (Exception ignored) {
                // Unresolvable home: fall through to the remaining checks.
            }
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            for (String envKey : List.of("SystemRoot", "ProgramFiles", "ProgramFiles(x86)", "ProgramData")) {
                String value = System.getenv(envKey);
                if (value == null || value.isBlank()) {
                    continue;
                }
                try {
                    Path sys = Path.of(value).toAbsolutePath().normalize();
                    if (Files.exists(sys)) {
                        sys = sys.toRealPath();
                    }
                    if (normalized.equals(sys) || normalized.startsWith(sys)) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        } else {
            String unixPath = normalized.toString().replace('\\', '/');
            for (String exact : UNIX_DANGEROUS_EXACT) {
                if (unixPath.equals(exact)) {
                    return true;
                }
            }
            for (String prefix : UNIX_DANGEROUS_PREFIXES) {
                if (unixPath.equals(prefix) || unixPath.startsWith(prefix + "/")) {
                    return true;
                }
            }
        }
        return false;
    }
}
