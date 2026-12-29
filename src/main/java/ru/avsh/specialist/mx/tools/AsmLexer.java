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

    /**
     * Словарь имён директив: лексер собирает из него наборы запрещённых слов,
     * {@link AbstractAsm} и {@link AsmMacro} сверяют команды строк. Общий дом
     * исключает расхождение написания между классами.
     */
    static final String DIR_ORG   = "ORG"  ;
    static final String DIR_END   = "END"  ;
    static final String DIR_EQU   = "EQU"  ;
    static final String DIR_DS    = "DS"   ;
    static final String DIR_DEFS  = "DEFS" ;
    static final String DIR_DB    = "DB"   ;
    static final String DIR_DEFB  = "DEFB" ;
    static final String DIR_DW    = "DW"   ;
    static final String DIR_DEFW  = "DEFW" ;

    static final String DIR_MACRO = "MACRO";
    static final String DIR_ENDM  = "ENDM" ;
    static final String DIR_REPT  = "REPT" ;
    static final String DIR_LOCAL = "LOCAL";
    static final String DIR_IF    = "IF"   ;
    static final String DIR_ELSE  = "ELSE" ;
    static final String DIR_ENDIF = "ENDIF";
    static final String DIR_ERROR = "ERROR";

    /** Имена операторов выражений: ключи вычислителя в {@link AbstractAsm}. */
    static final String OP_AND  = "AND" ;
    static final String OP_OR   = "OR"  ;
    static final String OP_XOR  = "XOR" ;
    static final String OP_MOD  = "MOD" ;
    static final String OP_LOW  = "LOW" ;
    static final String OP_HIGH = "HIGH";
    static final String OP_EQ   = "EQ"  ;
    static final String OP_NE   = "NE"  ;
    static final String OP_LT   = "LT"  ;
    static final String OP_LE   = "LE"  ;
    static final String OP_GT   = "GT"  ;
    static final String OP_GE   = "GE"  ;

    /**
     * Операторы выражений (регистр не важен): перехватываются вычислителем выражений
     * раньше символов, поэтому в именах меток и {@code EQU} запрещены. Со словами
     * диалекта и директивами не сливать: у мест проверки разная семантика — например,
     * метка с двоеточием может называться {@code ORG}, но не {@code AND}.
     */
    static final Set<String> OPERATOR_WORDS = Set.of(
            OP_AND, OP_OR, OP_XOR, OP_MOD, OP_LOW, OP_HIGH, OP_EQ,  OP_NE, OP_LT,  OP_LE,  OP_GT,  OP_GE);

    /**
     * Служебные слова макро-диалекта: в именах запрещены наравне с операторами.
     */
    static final Set<String> DIALECT_WORDS = Set.of(
            DIR_MACRO, DIR_ENDM, DIR_REPT, DIR_LOCAL, DIR_IF, DIR_ELSE, DIR_ENDIF, DIR_ERROR, "TITLE", "ASEG");

    private static final Map<String, Boolean> SINGLE_BYTE_MAP = new ConcurrentHashMap<>();
    private static final Map<String, String > DIAG_MAP        = buildDiagMap();

    private AsmLexer() {
        //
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
                if (DIR_END.equals(item.upperInstruction())) {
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

    /**
     * Разбирает строку без комментария: выделяет метку (с двоеточием или
     * по первой позиции), мнемонику и список операндов, результат кладёт
     * в {@code target}. Возвращает имя директивы для продолжения списка
     * по висячей запятой ({@code DB}/{@code DW}) либо {@code null}.
     * Пакетная видимость — развёртка макросов пере-разбирает подставленный
     * текст строк тела этим же парсером.
     */
    @Nullable
    static String parseSingleLine(final @NotNull String trimmed,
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
            // Метка с двоеточием однозначна: мнемоники и регистры разрешены
            // (корпус zexall.mac метит секции daa:, neg:, rld:), запрещены
            // только операторы выражений и служебные слова макро-диалекта.
            validateColonLabel(target.labelName, lineNo);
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
        if (trailingComma && (DIR_DB.equals(upperOp) || DIR_DEFB.equals(upperOp))) {
            return DIR_DB;
        }
        if (trailingComma && (DIR_DW.equals(upperOp) || DIR_DEFW.equals(upperOp))) {
            return DIR_DW;
        }
        return null;
    }

    /**
     * Проверяет идентификатор в стиле CP/M: первый символ — буква,
     * {@code _}, {@code $}, {@code ?}, {@code @}; дальше плюс цифры.
     * Одиночный {@code $} не имя, а текущий адрес в выражениях.
     */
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

    /**
     * Переводит ключевые фразы диагностики в латиницу заменой подстрок:
     * номера строк и имена символов остаются без изменений.
     */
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
        int  i     = 0;
        while (i < line.length()) {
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
                i++;
            } else if (ch == ';') {
                break;
            } else {
                if ((ch == '\'') && allowAfPrime && endsWithAf(out)) {
                    out.append(ch);
                    i++;
                    continue;
                }
                if ((ch == '\'') || (ch == '\"')) {
                    quote = ch;
                }
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    @NotNull
    static List<String> tokenizeLine(final @NotNull String line, final boolean allowAfPrime) {
        final List<String>  tokens = new ArrayList<>  ();
        final StringBuilder buf    = new StringBuilder();
        char quote = 0;

        int i = 0;
        while (i < line.length()) {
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
            i++;
        }
        if (!buf.isEmpty()) {
            tokens.add(buf.toString());
        }
        return tokens;
    }

    /** true = символ может начинать идентификатор метки. */
    static boolean isIdentStart(final char ch) {
        return Character.isLetter(ch) || (ch == '_') || (ch == '$') || (ch == '?') || (ch == '@');
    }

    /** true = символ может продолжать идентификатор метки. */
    static boolean isIdentChar(final char ch) {
        return isIdentStart(ch) || Character.isDigit(ch);
    }

    static void validateSymbolName(final @NotNull String name, final int lineNo, final @NotNull Predicate<String> reservedCheck) {
        if (name.isEmpty()) {
            throw new AsmError(lineNo, "пустая метка");
        }
        if (!isValidIdent(name)) {
            throw new AsmError(lineNo, "плохое имя '" + name + "'");
        }
        final String upper = name.toUpperCase(Locale.ROOT);
        if (isDirectiveOrKeyword(upper, reservedCheck) || OPERATOR_WORDS.contains(upper)) {
            throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
        }
    }

    /**
     * Проверяет метку, записанную с двоеточием: имя должно быть корректным
     * идентификатором и не совпадать с операторами выражений (они перехватываются
     * раньше символа) и со служебными словами макро-диалекта. Мнемоники, регистры
     * и условия разрешены — двоеточие снимает двусмысленность.
     */
    static void validateColonLabel(final @NotNull String name, final int lineNo) {
        if (name.isEmpty()) {
            throw new AsmError(lineNo, "пустая метка");
        }
        if (!isValidIdent(name)) {
            throw new AsmError(lineNo, "плохое имя '" + name + "'");
        }
        final String upper = name.toUpperCase(Locale.ROOT);
        if (OPERATOR_WORDS.contains(upper) || DIALECT_WORDS.contains(upper)) {
            throw new AsmError(lineNo, "зарезервированное имя '" + name + "'");
        }
    }

    private static Map<String, String> buildDiagMap() {
        final Map<String, String> m = new LinkedHashMap<>();
        m.put("вложенные определения макросов не поддерживаются", "nested macro definitions are not supported");
        m.put("висячая запятая без продолжения списка", "dangling comma without continuation");
        m.put("символ не представим этой кодировкой", "unmappable character for charset");
        m.put("превышена глубина вложенности макросов", "macro nesting depth exceeded");
        m.put("зависимости EQU/DS не сходятся", "EQU/DS dependencies did not converge");
        m.put("цикл или неразрешимая ссылка в EQU", "EQU cycle or unresolved symbol");
        m.put("недопустимая последовательность байтов", "invalid byte sequence");
        m.put("неподдержанная форма команды", "unsupported instruction form");
        m.put("не закрыт символьный литерал", "unclosed character literal");
        m.put("повторный else в блоке if", "duplicate else in if block");
        m.put("повторное объявление EQU", "duplicate EQU definition");
        m.put("rept без парного endm", "rept without matching endm");
        m.put("if без парного endif", "if without matching endif");
        m.put("зарезервированное имя", "reserved identifier");
        m.put("неизвестная команда", "unknown instruction");
        m.put("пустой элемент списка", "empty list item");
        m.put("неизвестный символ", "unknown identifier");
        m.put("вне тела макроса", "outside macro body");
        m.put("лишние операнды", "too many operands");
        m.put("некорректный размер", "invalid size");
        m.put("вне блока if", "outside if block");
        m.put("плохое имя", "invalid identifier");
        m.put("повтор имени", "duplicate label");
        m.put("пустая метка", "empty label");
        m.put("операндов", "operands");
        m.put("операнда", "operand");
        m.put("операнд", "operand");
        m.put("строка", "line");
        return Collections.unmodifiableMap(m);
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

    private static boolean endsWithAf(final CharSequence buf) {
        final int n = buf.length();
        return (n >= 2)
                && (Character.toUpperCase(buf.charAt(n - 2)) == 'A')
                && (Character.toUpperCase(buf.charAt(n - 1)) == 'F')
                && ((n == 2) || !isIdentChar(buf.charAt(n - 3)));
    }

    private static boolean isDirectiveOrKeyword(final @NotNull String token,
                                                final @NotNull Predicate<String> reservedCheck) {

        final String upper = token.toUpperCase(Locale.ROOT);
        return switch (upper) {
            case DIR_ORG, DIR_END, DIR_EQU, DIR_DB, DIR_DEFB, DIR_DW, DIR_DEFW, DIR_DS, DIR_DEFS -> true;
            default -> reservedCheck.test(token) || DIALECT_WORDS.contains(upper);
        };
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
        /** Строка вызова, породившая эту строку развёрткой макроса; {@code null} у обычных строк. */
        @Nullable  SourceLine origin;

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
