package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

final class AsmLexer {

    static final Charset DEFAULT_CHARSET = Charset.forName("KOI8-R");
    private static final Map<String, Boolean> SINGLE_BYTE_MAP = new ConcurrentHashMap<>();

    static final class CliError extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;
        CliError(final String msg) { super(msg); }
    }

    static final class SourceLine {
        final int lineNumber;
        final String rawLine;
        final List<String> operands = new ArrayList<>();
        @Nullable String labelName;
        @Nullable String instruction;
        @Nullable AsmError syntaxError;

        SourceLine(final int lineNumber, @Nullable final String rawLine) {
            this.lineNumber = lineNumber;
            this.rawLine = (rawLine == null) ? "" : rawLine;
        }

        @NotNull
        String upperInstruction() {
            return (instruction == null) ? "" : instruction.toUpperCase(Locale.ROOT);
        }
    }

    private AsmLexer() {}

    @NotNull
    static String loadText(final byte @NotNull [] raw, final @NotNull Charset cs, final @NotNull String file) {
        final CharsetDecoder dec = cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        final String decoded;
        try {
            decoded = dec.decode(ByteBuffer.wrap(raw)).toString();
        } catch (final CharacterCodingException ex) {
            throw new CliError(file + ": неверная кодировка " + cs.name() + " (" + ex.getClass().getSimpleName() + ")");
        }
        if (isOneByte(cs) && !cs.equals(StandardCharsets.UTF_8) && isStrictUtf8(raw)) {
            throw new CliError(file + ": обнаружен UTF-8 вместо " + cs.name() + ", добавьте --enc utf-8");
        }
        return decoded.startsWith("\uFEFF") ? decoded.substring(1) : decoded;
    }

    private static boolean isOneByte(final @NotNull Charset cs) {
        return SINGLE_BYTE_MAP.computeIfAbsent(cs.name(), name -> {
            int invalid = 0;
            for (int b = 0; b < 256; b++) {
                if (!canDecode(new byte[]{(byte) b}, cs)) invalid++;
            }
            return invalid <= 1;
        });
    }

    private static boolean isStrictUtf8(final byte @NotNull [] raw) {
        boolean hasHigh = false;
        boolean hasLead = false;
        for (final byte b : raw) {
            final int u = b & 0xFF;
            if ((u & 0x80) != 0) hasHigh = true;
            if ((u >= 0xC0) && (u <= 0xF7)) hasLead = true;
        }
        return hasHigh && hasLead && canDecode(raw, StandardCharsets.UTF_8);
    }

    private static boolean canDecode(final byte @NotNull [] raw, final @NotNull Charset cs) {
        try {
            cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw));
            return true;
        } catch (final CharacterCodingException _) {
            return false;
        }
    }

    @NotNull
    static List<SourceLine> parseLines(final @NotNull String text,
                                       final boolean allowAfPrime,
                                       final @NotNull Predicate<String> reservedCheck) {

        final String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        final List<SourceLine> parsed = new ArrayList<>(lines.length);
        String pendingListDirective = null;

        for (int idx = 0; idx < lines.length; idx++) {
            final int lineNo = idx + 1;
            String current = lines[idx];
            final String cleanCheck = removeComment(current, allowAfPrime).trim();

            if (pendingListDirective != null) {
                if (cleanCheck.isEmpty()) {
                    continue;
                }
                String body = cleanCheck;
                if (body.regionMatches(true, 0, pendingListDirective, 0, pendingListDirective.length())
                        && (body.length() == pendingListDirective.length()
                        || Character.isWhitespace(body.charAt(pendingListDirective.length())))) {
                    body = body.substring(pendingListDirective.length()).trim();
                }
                current = "    " + pendingListDirective + ' ' + body;
                pendingListDirective = null;
            }

            final String trimmed = removeComment(current, allowAfPrime).trim();
            final boolean startsAtCol1 = !current.isEmpty() && !Character.isWhitespace(current.charAt(0));
            final SourceLine item = new SourceLine(lineNo, trimmed);

            try {
                final String nextCont = parseSingleLine(trimmed, lineNo, startsAtCol1, allowAfPrime, reservedCheck, item);
                if ("END".equals(item.upperInstruction())) {
                    parsed.add(item);
                    break;
                }
                pendingListDirective = nextCont;
            } catch (final AsmError err) {
                item.syntaxError = err;
            }
            parsed.add(item);
        }

        if (pendingListDirective != null && !parsed.isEmpty()) {
            final SourceLine last = parsed.getLast();
            if (last.syntaxError == null) {
                last.syntaxError = new AsmError(last.lineNumber, "висячая запятая без продолжения списка");
            }
        }
        return parsed;
    }

    @Nullable
    private static String parseSingleLine(final @NotNull String trimmed,
                                          final int lineNo,
                                          final boolean startsAtCol1,
                                          final boolean allowAfPrime,
                                          final @NotNull Predicate<String> reservedCheck,
                                          final @NotNull SourceLine target) {

        final List<String> tokens = tokenizeLine(trimmed, allowAfPrime);
        if (tokens.isEmpty()) {
            return null;
        }

        final String head = tokens.getFirst();
        final int colonIdx = head.indexOf(':');
        if (colonIdx > 0) {
            target.labelName = head.substring(0, colonIdx);
            validateSymbolName(target.labelName, lineNo, reservedCheck);
            final String afterColon = head.substring(colonIdx + 1);
            if (afterColon.isEmpty()) {
                tokens.removeFirst();
            } else {
                tokens.set(0, afterColon);
            }
        } else if (colonIdx == 0) {
            throw new AsmError(lineNo, "пустая метка");
        } else if (startsAtCol1 && !isDirectiveOrKeyword(head, reservedCheck) && isValidIdent(head)) {
            target.labelName = head;
            validateSymbolName(target.labelName, lineNo, reservedCheck);
            tokens.removeFirst();
        }

        if (tokens.isEmpty()) {
            return null;
        }

        target.instruction = tokens.removeFirst();
        final String upperOp = target.upperInstruction();

        StringBuilder argBuf = null;
        boolean trailingComma = false;
        for (final String tok : tokens) {
            if (",".equals(tok)) {
                target.operands.add(argBuf == null ? "" : argBuf.toString());
                argBuf = null;
                trailingComma = true;
            } else {
                if (argBuf == null) {
                    argBuf = new StringBuilder(tok);
                } else {
                    argBuf.append(' ').append(tok);
                }
                trailingComma = false;
            }
        }

        if (argBuf != null) {
            target.operands.add(argBuf.toString());
            return null;
        }
        if (trailingComma && ("DB".equals(upperOp) || "DEFB".equals(upperOp))) {
            return "DB";
        }
        if (trailingComma && ("DW".equals(upperOp) || "DEFW".equals(upperOp))) {
            return "DW";
        }
        return null;
    }

    private static boolean endsWithAf(final CharSequence buf) {
        final int n = buf.length();
        return n >= 2 && Character.toUpperCase(buf.charAt(n - 2)) == 'A'
                && Character.toUpperCase(buf.charAt(n - 1)) == 'F'
                && (n == 2 || !isIdentChar(buf.charAt(n - 3)));
    }

    static boolean isValidIdent(final String s) {
        if (s.isEmpty() || "$".equals(s) || !isIdentStart(s.charAt(0))) return false;
        for (int i = 1; i < s.length(); i++) if (!isIdentChar(s.charAt(i))) return false;
        return true;
    }

    static String translateDiag(final String msg) {
        String res = msg;
        for (final var entry : DIAG_MAP.entrySet()) res = res.replace(entry.getKey(), entry.getValue());
        return res;
    }

    static String removeComment(final String line, final boolean allowAf) {
        final var sb = new StringBuilder();
        char q = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (q != 0) {
                sb.append(c);
                if (c == q) {
                    if (i + 1 < line.length() && line.charAt(i + 1) == q) sb.append(line.charAt(++i));
                    else q = 0;
                }
            } else if (c == ';') break;
            else {
                if (c == '"' || (c == '\'' && !(allowAf && endsWithAf(sb)))) q = c;
                sb.append(c);
            }
        }
        return sb.toString();
    }


}
