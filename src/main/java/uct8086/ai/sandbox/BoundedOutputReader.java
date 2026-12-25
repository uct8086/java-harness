package uct8086.ai.sandbox;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;

/**
 * Reads a process stream with a hard character cap and bounded memory: once the cap is
 * exceeded, output is flagged truncated and remaining bytes are drained (never buffered)
 * so the child does not block on a full pipe while the timeout still applies.
 */
final class BoundedOutputReader {

    private final InputStream input;
    private final int maxChars;
    private final StringBuilder output = new StringBuilder();
    private final StringBuilder currentLine = new StringBuilder();
    private int totalChars = 0;
    private int lineCount = 0;
    private boolean truncated = false;
    private boolean lastWasCR = false;

    BoundedOutputReader(InputStream input, int maxChars) {
        this.input = input;
        this.maxChars = Math.max(1, maxChars);
    }

    void read() {
        char[] buffer = new char[4096];
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, Charset.defaultCharset()))) {
            int n;
            while ((n = reader.read(buffer)) != -1) {
                for (int i = 0; i < n; i++) {
                    handleChar(buffer[i]);
                }
            }
            if (currentLine.length() > 0) {
                finishLine();
            }
        } catch (IOException ignored) {
            // Stream closed because the process was destroyed/timed out.
        }
    }

    private void handleChar(char c) {
        if (c == '\r') {
            finishLine();
            lastWasCR = true;
            return;
        }
        if (c == '\n') {
            if (lastWasCR) {
                lastWasCR = false;
            } else {
                finishLine();
            }
            return;
        }
        lastWasCR = false;
        if (truncated) {
            return;
        }
        if ((long) totalChars + currentLine.length() + 1 > maxChars) {
            truncated = true;
            currentLine.setLength(0);
            return;
        }
        currentLine.append(c);
    }

    private void finishLine() {
        if (truncated) {
            currentLine.setLength(0);
            return;
        }
        long add = currentLine.length() + 1L;
        if ((long) totalChars + add > maxChars) {
            truncated = true;
            currentLine.setLength(0);
            return;
        }
        if (lineCount > 0) {
            output.append('\n');
        }
        output.append(currentLine);
        totalChars += (int) add;
        lineCount++;
        currentLine.setLength(0);
    }

    String output() {
        return output.toString();
    }

    boolean truncated() {
        return truncated;
    }
}
