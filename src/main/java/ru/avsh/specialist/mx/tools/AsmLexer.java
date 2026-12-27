package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Лексический анализатор и декодер исходников ассемблеров {@link Asm8080} и {@link AsmZ80}.
 *
 * <p>Отвечает за строгое чтение байтов в выбранной кодировке (с защитой от случайной
 * подмены UTF-8 на однобайтовую кодировку), удаление комментариев с учётом строковых
 * литералов и регистра {@code AF'}, объединение многострочных списков {@code DB}/{@code DW}
 * после висячей запятой (с пропуском пустых строк и комментариев), проверку идентификаторов
 * в стиле CP/M ({@code _}, {@code $}, {@code ?}, {@code @}) и перевод диагностики в латиницу.</p>
 *
 * @author AVSh
 */
final class AsmLexer {
    static final Charset DEFAULT_CHARSET = Charset.forName("KOI8-R");

    private static final Map<String, Boolean> SINGLE_BYTE_MAP = new ConcurrentHashMap<>();
    private static final Map<String, String > DIAG_MAP        = buildDiagMap();

    private AsmLexer() {
        //
    }

    private static Map<String, String> buildDiagMap() {
        final Map<String, String> m = new LinkedHashMap<>();
        m.put("висячая запятая без продолжения списка", "dangling comma without continuation");
        m.put("цикл или неразрешимая ссылка в EQU", "EQU cycle or unresolved symbol");
        m.put("зависимости EQU/DS не сходятся", "EQU/DS dependencies did not converge");
        m.put("недопустимая последовательность байтов", "invalid byte sequence");
        m.put("символ не представим этой кодировкой", "unmappable character for charset");
        m.put("не закрыт символьный литерал", "unclosed character literal");
        m.put("неподдержанная форма команды", "unsupported instruction form");
        m.put("повторное объявление EQU", "duplicate EQU definition");
        m.put("зарезервированное имя", "reserved identifier");
        m.put("неизвестная команда", "unknown instruction");
        m.put("неизвестный символ", "unknown identifier");
        m.put("некорректный размер", "invalid size");
        m.put("пустой элемент списка", "empty list item");
        m.put("лишние операнды", "too many operands");
        m.put("операндов", "operands");
        m.put("операнда", "operand");
        m.put("операнд", "operand");
        m.put("повтор имени", "duplicate label");
        m.put("плохое имя", "invalid identifier");
        m.put("пустая метка", "empty label");
        m.put("строка", "line");
        return Collections.unmodifiableMap(m);
    }

    /**
     * Декодирует байты исходника указанной кодировкой без автоподстановки.
     *
     * @param raw  содержимое файла в байтах
     * @param cs   целевая кодировка
     * @param file имя файла для диагностических сообщений
     * @return декодированный текст без BOM
     * @throws CliError при неверной кодировке или при попытке прочитать UTF-8 как однобайтовую
     */
    @NotNull
    static String loadText(final byte @NotNull [] raw, final @NotNull Charset cs, final @NotNull String file) {
        final CharsetDecoder dec = cs.newDecoder()
                .onMalformedInput     (CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        final String decoded;
        try {
            decoded = dec.decode(ByteBuffer.wrap(raw)).toString();
        } catch (final CharacterCodingException ex) {
            throw new CliError(formatDecodeError(ex, raw, cs, file));
        }
        if (isOneByte(cs) && !cs.equals(StandardCharsets.UTF_8) && isStrictUtf8(raw)) {
            throw new CliError(file + ": обнаружен UTF-8 вместо " + cs.name() + ", добавьте --enc utf-8");
        }
        return decoded.startsWith("\uFEFF") ? decoded.substring(1) : decoded;
    }

    /**
     * Разбирает текст исходника на список строк {@link SourceLine} до директивы {@code END}.
     *
     * @param text          исходный текст программы
     * @param allowAfPrime  разрешать ли апостроф после имени регистра {@code AF'} (режим Z80)
     * @param reservedCheck проверка зарезервированных мнемоник и регистров целевого процессора
     * @return список разобранных строк с метками, мнемониками и операндами
     */
    @NotNull
    static List<SourceLine> parseLines(final @NotNull String text,
                                       final boolean allowAfPrime,
                                       final @NotNull Predicate<String> reservedCheck) {

        final String[] lines = text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .split  ("\n", -1);
        final List<SourceLine> parsed = new ArrayList<>(lines.length);
        String pendingListDirective   = null;

        for (int idx = 0; idx < lines.length; idx++) {
            final int    lineNo     = idx  +  1 ;
                  String current    = lines[idx];
            final String cleanCheck = removeComment(current, allowAfPrime).trim();

            if (pendingListDirective != null) {
                if (cleanCheck.isEmpty()) {
                    continue;
                }
                String body = cleanCheck;
                if (   body.regionMatches(true, 0, pendingListDirective, 0, pendingListDirective.length())
                    && (   (body.length() == pendingListDirective.length())
                        || Character.isWhitespace(body.charAt(pendingListDirective.length())))) {
                    body = body.substring(pendingListDirective.length()).trim();
                }
                current = "    " + pendingListDirective + ' ' + body;
                pendingListDirective = null;
            }

            final String     trimmed      = removeComment(current, allowAfPrime).trim();
            final boolean    startsAtCol1 = !current.isEmpty() && !Character.isWhitespace(current.charAt(0));
            final SourceLine item         = new SourceLine(lineNo, trimmed);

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

    private static String formatDecodeError(final CharacterCodingException ex,
                                            final byte[]  raw,
                                            final Charset cs ,
                                            final String  file) {

        final StringBuilder msg = new StringBuilder(file)
                .append(": байты не читаются как ")
                .append(cs.name());
        if (ex instanceof MalformedInputException) {
            final CharsetDecoder probe = cs.newDecoder()
                    .onMalformedInput     (CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            final ByteBuffer  buf = ByteBuffer.wrap(raw);
            final CoderResult res = probe.decode(buf, CharBuffer.allocate(raw.length + 1), true);
            if (res.isError()) {
                msg.append(" (недопустимая последовательность байтов) в строке ").append(countLine(raw, buf.position()));
            }
        }
        return msg.toString();
    }

    private static int countLine(final byte[] raw, final int offset) {
        int line = 1;
        for (int i = 0; (i < offset) && (i < raw.length); i++) {
            if (raw[i] == '\n') {
                line++;
            }
        }
        return line;
    }

    private static boolean isOneByte(final @NotNull Charset cs) {
        return SINGLE_BYTE_MAP.computeIfAbsent(cs.name(), name -> {
            int invalid = 0;
            for (int b = 0; b < 256; b++) {
                if (!canDecode(new byte[]{(byte) b}, cs)) {
                    invalid++;
                }
            }
            return invalid <= 1;
        });
    }

    private static boolean isStrictUtf8(final byte @NotNull [] raw) {
        boolean hasHigh = false;
        boolean hasLead = false;
        for (final byte b : raw) {
            final int u = b & 0xFF;
            if ((u & 0x80) != 0) {
                hasHigh = true;
            }
            if ((u >= 0xC0) && (u <= 0xF7)) {
                hasLead = true;
            }
        }
        return hasHigh && hasLead && canDecode(raw, StandardCharsets.UTF_8);
    }

    private static boolean canDecode(final byte @NotNull [] raw, final @NotNull Charset cs) {
        try {
            cs.newDecoder()
                    .onMalformedInput      (CodingErrorAction.REPORT)
                    .onUnmappableCharacter (CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw));
            return true ;
        } catch (final CharacterCodingException _) {
            return false;
        }
    }

    @Nullable
    private static String parseSingleLine(final @NotNull String trimmed,
                                          final int     lineNo      ,
                                          final boolean startsAtCol1,
                                          final boolean allowAfPrime,
                                          final @NotNull Predicate<String> reservedCheck,
                                          final @NotNull SourceLine target) {

        final List<String> tokens = tokenizeLine(trimmed, allowAfPrime);
        if (tokens.isEmpty()) {
            return null;
        }

        final String head  = tokens.getFirst();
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

        target.instruction   = tokens.removeFirst();
        final String upperOp = target.upperInstruction();

        StringBuilder argBuf  = null ;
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
        return (n >= 2)
                && (Character.toUpperCase(buf.charAt(n - 2)) == 'A')
                && (Character.toUpperCase(buf.charAt(n - 1)) == 'F')
                && ((n == 2) || !isIdentChar(buf.charAt(n - 3)));
    }

    static boolean isValidIdent(final String s) {
        if (s.isEmpty() || "$".equals(s) || !isIdentStart(s.charAt(0))) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            if (!isIdentChar(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    static String translateDiag(final String msg) {
        String res = msg;
        for (final var entry : DIAG_MAP.entrySet()) {
            res = res.replace(entry.getKey(), entry.getValue());
        }
        return res;
    }

    @NotNull
    static String removeComment(final @NotNull String line, final boolean allowAfPrime) {
        final StringBuilder out = new StringBuilder(line.length());
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char ch = line.charAt(i);
            if (quote != 0) {
                out.append(ch);
                if (ch == quote) {
                    if ((i + 1 < line.length()) && (line.charAt(i + 1) == quote)) {
                        out.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (ch == ';') {
                break;
            } else {
                if ((ch == '\'') && allowAfPrime && endsWithAf(out)) {
                    out.append(ch);
                    continue;
                }
                if ((ch == '\'') || (ch == '\"')) {
                    quote = ch;
                }
                out.append(ch);
            }
        }
        return out.toString();
    }

    @NotNull
    static List<String> tokenizeLine(final @NotNull String line, final boolean allowAfPrime) {
        final List<String>  tokens = new ArrayList<>  ();
        final StringBuilder buf    = new StringBuilder();
        char quote = 0;

        for (int i = 0; i < line.length(); i++) {
            final char ch = line.charAt(i);
            if (quote != 0) {
                buf.append(ch);
                if (ch == quote) {
                    if ((i + 1 < line.length()) && (line.charAt(i + 1) == quote)) {
                        buf.append(quote);
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if ((ch == '\'') && allowAfPrime && endsWithAf(buf)) {
                buf.append(ch);
            } else if ((ch == '\'') || (ch == '\"')) {
                quote = ch;
                buf.append(ch);
            } else if (Character.isWhitespace(ch)) {
                if (!buf.isEmpty()) {
                    tokens.add(buf.toString());
                    buf.setLength(0);
                }
            } else if (ch == ',') {
                if (!buf.isEmpty()) {
                    tokens.add(buf.toString());
                    buf.setLength(0);
                }
                tokens.add(",");
            } else {
                buf.append(ch);
            }
        }
        if (!buf.isEmpty()) {
            tokens.add(buf.toString());
        }
        return tokens;
    }

    static boolean isIdentStart(final char ch) {
        return Character.isLetter(ch) || (ch == '_') || (ch == '$') || (ch == '?') || (ch == '@');
    }

    static boolean isIdentChar(final char ch) {
        return isIdentStart(ch) || Character.isDigit(ch);
    }

    private static boolean isDirectiveOrKeyword(final @NotNull String token,
                                                final @NotNull Predicate<String> reservedCheck) {

        return switch (token.toUpperCase(Locale.ROOT)) {
            case "ORG", "END", "EQU", "DB", "DEFB", "DW", "DEFW", "DS", "DEFS" -> true;
            default -> reservedCheck.test(token);
        };
    }

    static void validateSymbolName(final @NotNull String name,
                                   final int lineNo,
                                   final @NotNull Predicate<String> reservedCheck) {

        if (name.isEmpty()) {
            throw new AsmError(lineNo, "пустая метка");
        }
        if (!isValidIdent(name)) {
            throw new AsmError(lineNo, "плохое имя '" + name + "'");
        }
        final String upper = name.toUpperCase(Locale.ROOT);
        if (isDirectiveOrKeyword(upper, reservedCheck)
                || "AND" .equals(upper)
                || "OR"  .equals(upper)
                || "XOR" .equals(upper)
                || "MOD" .equals(upper)
                || "LOW" .equals(upper)
                || "HIGH".equals(upper)) {
            throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
        }
    }

    static final class CliError extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        CliError(final String msg) {
            super(msg);
        }
    }

    static final class SourceLine {
        final int           lineNumber;
        final String        rawLine   ;
        final List<String>  operands = new ArrayList<>();
        @Nullable  String   labelName  ;
        @Nullable  String   instruction;
        @Nullable  AsmError syntaxError;

        SourceLine(final int  lineNumber, @Nullable final String rawLine) {
            this.lineNumber = lineNumber;
            this.rawLine    = (rawLine == null) ? "" : rawLine;
        }

        @NotNull
        String upperInstruction() {
            return (instruction == null) ? "" : instruction.toUpperCase(Locale.ROOT);
        }
    }
}
