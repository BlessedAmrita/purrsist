// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.Text;
import dev.amritap.purrsist.internal.runtime.RunView;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The dashboard, drawn in a terminal ("purrsist watch").
 *
 * It uses the same sprite file as the web page (web/sprites.json), with smaller
 * "mini-" cats drawn for the terminal (a character is a whole pixel wide, so the
 * web cats would fill the screen), and the same rules: the cat's pose is the run's state, its position is progress, its width is
 * budget used, kibble is calls still to do, the can is the report.
 *
 * Pixels are drawn with the "upper half block" character ▀: its top half takes the
 * text colour and its bottom half the background colour, so one character cell
 * shows two pixels stacked. Colours are 24-bit ANSI escape codes, which Windows
 * Terminal, VS Code and most Linux terminals understand.
 *
 * Everything here is a pure function from run data to a string, so it is easy to test.
 */
public final class TerminalView {

    private static final String RESET = "\u001b[0m";
    private static final int SCENE_W = 64;
    private static final int SCENE_H = 20; // pixels, so 10 terminal lines
    private static final int ROOF = 16;    // the y where things stand

    private static final Map<Character, int[]> PAL = Map.of(
            'k', rgb(0x111111), 'd', rgb(0x333333), 'w', rgb(0xFFFFFF), 'o', rgb(0xD6803C),
            'p', rgb(0xE8A096), 'g', rgb(0xD6CFC3),
            // scene-only colours
            's', rgb(0xE6E1D7), 'b', rgb(0xBEB8AD), 'r', rgb(0x111111), 'R', rgb(0x333333));
    private static final int[] ORANGE = rgb(0xD6803C);
    private static final int[] MUTED = rgb(0x8A857C);

    private static final Map<String, String> POSE = Map.of(
            "running", "leap", "waiting", "sit", "interrupted", "sleep",
            "completed", "sit", "failed", "fall", "cancelled", "sleep");
    private static final Map<String, String> LABEL = Map.of(
            "running", "Running", "waiting", "Waiting for you", "interrupted", "Interrupted",
            "completed", "Completed", "failed", "Failed", "cancelled", "Cancelled");

    private final JsonNode sprites;
    private final boolean color;

    public TerminalView(boolean color) {
        this.color = color;
        try (InputStream in = TerminalView.class.getResourceAsStream("/web/sprites.json")) {
            if (in == null) {
                throw new IllegalStateException("web/sprites.json is missing from the jar");
            }
            this.sprites = Json.parse(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the sprites", e);
        }
    }

    // ------------------------------------------------------------------ screens

    /** One run, with its scene. */
    public String run(ObjectNode run, ArrayNode events, int timelineLines) {
        String state = run.path("state").asText();
        int progress = run.path("progress").asInt();
        int budget = run.path("budgetUsed").asInt();
        StringBuilder out = new StringBuilder();

        out.append(' ').append(bold("PURRSIST")).append(dim("  ·  ")).append(bold(run.path("job").asText()))
                .append("   ").append(badge(state)).append('\n');
        out.append(' ').append(dim(Text.shorten(run.path("runId").asText() + " · " + run.path("goal").asText(), SCENE_W + 10)))
                .append("\n\n");
        out.append(scene(run, state, progress));

        JsonNode b = run.path("budget");
        out.append(String.format(" %-9s %s %3d%%%n", "Progress", bar(progress, 30, null), progress));
        out.append(String.format(" %-9s %s %3d%%  %s%n", "Budget", bar(budget, 30, ORANGE), budget,
                dim("steps " + run.path("steps").asInt() + "/" + b.path("maxSteps").asInt()
                        + ", tokens " + run.path("tokens").asLong())));
        out.append(String.format(" %-9s %d/%d done%s%n", "Calls", run.path("toolCallsDone").asInt(),
                run.path("toolCalls").asInt(),
                run.path("toolCallsFailed").asInt() > 0 ? ", " + run.path("toolCallsFailed").asInt() + " failed" : ""));
        if (run.path("resumes").asInt() > 0) {
            out.append(String.format(" %-9s picked up %d time(s) after a crash or pause, %d result(s) reused%n",
                    "Resumed", run.path("resumes").asInt(), run.path("reusedResults").asInt()));
        }

        for (JsonNode p : run.path("pendingApprovals")) {
            String what = p.path("repeat").asBoolean() ? "Run again? " : "Needs approval: ";
            out.append('\n').append(paint(" ! " + what + p.path("tool").asText().replace("__", ": "), ORANGE, true))
                    .append('\n')
                    .append(dim("   purrsist approve " + run.path("runId").asText()
                            + (p.path("key").asText().contains("~") ? " (or --deny)" : "")
                            + "   or use the dashboard")).append('\n');
        }
        if ("sdk".equals(run.path("source").asText()) && "interrupted".equals(state)) {
            out.append('\n').append(dim(" Script not running. Run it again (same command) to continue."))
                    .append('\n');
        }
        if (run.path("resumable").asBoolean() && "interrupted".equals(state)) {
            out.append('\n').append(dim(" Worker stopped. Continue with: purrsist resume " + run.path("runId").asText()))
                    .append('\n');
        }

        out.append('\n').append(bold(" TIMELINE")).append('\n');
        int from = Math.max(0, events.size() - timelineLines);
        for (int i = from; i < events.size(); i++) {
            JsonNode e = events.get(i);
            String mark = switch (e.path("status").asText("")) {
                case "OK", "OK_EMPTY" -> "✓";
                case "" -> "·";
                default -> "✗";
            };
            out.append("  ").append(dim(RunView.formatTime(e.path("at").asLong()))).append("  ")
                    .append(mark).append(' ').append(Text.shorten(e.path("text").asText(), SCENE_W)).append('\n');
        }
        return out.toString();
    }

    /** All runs, one line each. */
    public String list(List<ObjectNode> runs) {
        StringBuilder out = new StringBuilder();
        // On a dark terminal the black outline would vanish, so the logo sits on a light tile.
        List<String> tile = new ArrayList<>();
        List<String> logo = rows("logo");
        String blank = ".".repeat(width(logo) + 4);
        tile.add(blank);
        logo.forEach(r -> tile.add(".." + r + ".".repeat(width(logo) - r.length()) + ".."));
        tile.add(blank);
        out.append(pixels(tile, 's')).append('\n');
        out.append(bold(" PURRSIST")).append(dim("  ·  crash-safe AI agent runs. Every step is written down first."))
                .append("\n\n");
        if (runs.isEmpty()) {
            return out.append(" No runs yet. Try: purrsist demo\n").toString();
        }
        for (ObjectNode run : runs) {
            int progress = run.path("progress").asInt();
            out.append(String.format(" %-36s %s %s %3d%%  %s%n", Text.shorten(run.path("runId").asText(), 36),
                    badge(run.path("state").asText()), bar(progress, 16, null), progress,
                    dim(run.path("job").asText())));
        }
        out.append('\n').append(dim(" purrsist watch <run-id> shows one run with its cat")).append('\n');
        return out.toString();
    }

    // ------------------------------------------------------------------ the scene

    private String scene(JsonNode run, String state, int progress) {
        char[][] px = new char[SCENE_H][SCENE_W];
        for (char[] row : px) {
            java.util.Arrays.fill(row, 's');
        }
        // a few buildings behind
        int[][] buildings = {{2, 7, 8}, {12, 4, 6}, {20, 9, 9}, {33, 5, 7}, {42, 8, 8}, {52, 3, 10}};
        for (int[] bld : buildings) {
            for (int y = bld[1]; y < ROOF; y++) {
                for (int x = bld[0]; x < Math.min(SCENE_W, bld[0] + bld[2]); x++) {
                    px[y][x] = 'b';
                }
            }
        }
        // the roof: a parapet line, then the dark roof
        for (int x = 0; x < SCENE_W; x++) {
            px[ROOF][x] = 'r';
            for (int y = ROOF + 1; y < SCENE_H; y++) {
                px[y][x] = 'R';
            }
        }

        List<String> can = rows(run.path("reportFile").isTextual() ? "mini-canOpen" : "mini-can");
        int canX = SCENE_W - width(can) - 1;
        stamp(px, can, canX, ROOF - can.size());

        List<String> cat = rows("mini-" + POSE.get(state) + "-" + run.path("weight").asInt());
        int last = canX - width(cat) - 2;
        int catX = ("completed".equals(state) || "waiting".equals(state)) ? last
                : 1 + (int) Math.round((last - 1) * progress / 100.0);
        int lift = "leap".equals(POSE.get(state)) ? 2 : 0;
        stamp(px, cat, catX, ROOF - cat.size() - lift);

        int remaining = Math.max(0, run.path("toolCalls").asInt() - run.path("toolCallsDone").asInt());
        List<String> kibble = rows("mini-kibble");
        int room = canX - (catX + width(cat) + 2);
        int shown = Math.min(Math.min(remaining, 6), Math.max(0, room / (width(kibble) + 2)));
        for (int i = 0; i < shown; i++) {
            stamp(px, kibble, catX + width(cat) + 2 + i * (width(kibble) + 2), ROOF - kibble.size());
        }
        if ("sleep".equals(POSE.get(state))) {
            List<String> zz = rows("zz");
            stamp(px, zz, Math.min(SCENE_W - width(zz), catX + width(cat)), Math.max(0, ROOF - cat.size() - 6));
        }

        List<String> lines = new ArrayList<>();
        for (char[] row : px) {
            lines.add(new String(row));
        }
        return pixels(lines, 's') + "\n";
    }

    private List<String> rows(String name) {
        List<String> out = new ArrayList<>();
        sprites.path(name).forEach(r -> out.add(r.asText()));
        if (out.isEmpty()) {
            throw new IllegalStateException("No sprite named " + name);
        }
        return out;
    }

    private static int width(List<String> sprite) {
        return sprite.stream().mapToInt(String::length).max().orElse(0);
    }

    private static void stamp(char[][] px, List<String> sprite, int x0, int y0) {
        for (int y = 0; y < sprite.size(); y++) {
            String row = sprite.get(y);
            for (int x = 0; x < row.length(); x++) {
                int tx = x0 + x;
                int ty = y0 + y;
                if (row.charAt(x) != '.' && ty >= 0 && ty < px.length && tx >= 0 && tx < px[0].length) {
                    px[ty][tx] = row.charAt(x);
                }
            }
        }
    }

    /**
     * Two pixel rows per text line, with ▀. Transparent pixels ('.') take the
     * background colour {@code fill}, or the terminal's own background if null.
     */
    String pixels(List<String> sprite, Character fill) {
        int w = width(sprite);
        StringBuilder out = new StringBuilder();
        for (int y = 0; y < sprite.size(); y += 2) {
            out.append(' ');
            for (int x = 0; x < w; x++) {
                char top = at(sprite, x, y, fill);
                char bottom = at(sprite, x, y + 1, fill);
                if (!color) {
                    // Without colour only shapes are left, so the sky must stay empty.
                    top = fill != null && top == fill ? '.' : top;
                    bottom = fill != null && bottom == fill ? '.' : bottom;
                    out.append(top == '.' && bottom == '.' ? ' ' : top == '.' ? '▄' : bottom == '.' ? '▀' : '█');
                    continue;
                }
                if (top == '.' && bottom == '.') {
                    out.append(RESET).append(' ');
                } else if (top == '.') {
                    out.append(RESET).append(fg(PAL.get(bottom))).append('▄');
                } else if (bottom == '.') {
                    out.append(RESET).append(fg(PAL.get(top))).append('▀');
                } else {
                    out.append(fg(PAL.get(top))).append(bg(PAL.get(bottom))).append('▀');
                }
            }
            out.append(color ? RESET : "");
            if (y + 2 < sprite.size()) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static char at(List<String> sprite, int x, int y, Character fill) {
        char c = y < sprite.size() && x < sprite.get(y).length() ? sprite.get(y).charAt(x) : '.';
        return c == '.' && fill != null ? fill : c;
    }

    // ------------------------------------------------------------------ text helpers

    private String bar(int percent, int cells, int[] rgb) {
        int filled = (int) Math.round(cells * Math.max(0, Math.min(100, percent)) / 100.0);
        String on = "█".repeat(filled);
        String off = "░".repeat(cells - filled);
        return color ? (rgb == null ? on : fg(rgb) + on + RESET) + fg(MUTED) + off + RESET : on + off;
    }

    private String badge(String state) {
        String text = String.format(" %-15s ", LABEL.get(state).toUpperCase());
        if (!color) {
            return "[" + text.trim() + "]";
        }
        return switch (state) {
            case "waiting" -> "\u001b[1m" + bg(ORANGE) + fg(rgb(0x111111)) + text + RESET;
            case "completed" -> "\u001b[1m" + bg(rgb(0xF6F4EE)) + fg(rgb(0x111111)) + text + RESET;
            case "failed" -> "\u001b[1m" + bg(rgb(0x333333)) + fg(rgb(0xF6F4EE)) + text + RESET;
            case "running" -> "\u001b[1m" + bg(rgb(0xBEB8AD)) + fg(rgb(0x111111)) + text + RESET;
            default -> fg(MUTED) + "\u001b[7m" + text + RESET;
        };
    }

    private String bold(String s) {
        return color ? "\u001b[1m" + s + RESET : s;
    }

    private String dim(String s) {
        return color ? fg(MUTED) + s + RESET : s;
    }

    private String paint(String s, int[] rgb, boolean strong) {
        return color ? (strong ? "\u001b[1m" : "") + fg(rgb) + s + RESET : s;
    }

    private static String fg(int[] c) {
        return "\u001b[38;2;" + c[0] + ";" + c[1] + ";" + c[2] + "m";
    }

    private static String bg(int[] c) {
        return "\u001b[48;2;" + c[0] + ";" + c[1] + ";" + c[2] + "m";
    }

    private static int[] rgb(int hex) {
        return new int[] {(hex >> 16) & 0xFF, (hex >> 8) & 0xFF, hex & 0xFF};
    }

}
