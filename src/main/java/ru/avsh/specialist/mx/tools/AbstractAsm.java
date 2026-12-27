package ru.avsh.specialist.mx.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.BiFunction;

import static ru.avsh.specialist.mx.tools.AsmLexer.*;

/**
 * Базовый многораундовый ассемблер с разрешением зависимостей {@code EQU}/{@code DS},
 * вычислением арифметических выражений (включая унарные {@code +}/{@code -} и сокращения RAMFOS
 * {@code Cxx}/{@code Txx}), генерацией листинга и сборкой непрерывного образа памяти.
 * Наследники ({@link Asm8080}, {@link AsmZ80}) реализуют только кодирование инструкций CPU.
 *
 * @see AsmLexer
 * @see AsmResult
 *
 * @author AVSh
 */
abstract class AbstractAsm {
    /** Максимум раундов разрешения зависимостей EQU/DS. */
    protected static final int MAX_CONV_PASSES    = 32;
    /** Наибольшее число байтов в одной строке листинга. */
    protected static final int BYTES_PER_LST_LINE =  8;

    protected final Charset cs;
    protected final List<SourceLine> program;
    protected final Map<String, Integer> symTable           = new TreeMap<>();
    protected final NavigableMap<Integer, Integer> memBytes = new TreeMap<>();
    protected final List<int[] > dsZones  = new ArrayList    <>();
    protected final  Set<String> equNames = new LinkedHashSet<>();
    protected final List<String> lstLines = new ArrayList    <>();
    protected final  Set<String> diagList = new LinkedHashSet<>();

    protected boolean unresolvedRef ;
    protected int     minOrigin = -1;
    protected int     overwriteCount;
    protected int     curAddr   ;
    protected boolean strictMode;
    protected boolean emitMode  ;

    protected AbstractAsm(final @NotNull Charset cs, final @NotNull List<SourceLine> program) {
        this.cs      = cs;
        this.program = program;
    }

    private static boolean isSingleQuotedString(final @NotNull String s) {
        final char q = s.charAt(0);
        int pos = 1;
        while (pos < s.length()) {
            if (s.charAt(pos) != q) {
                pos++;
            } else if ((pos + 1 < s.length()) && (s.charAt(pos + 1) == q)) {
                pos += 2;
            } else {
                return s.substring(pos + 1).trim().isEmpty();
            }
        }
        return false;
    }

    @NotNull
    private static String stripQuotes(final @NotNull String s, final int lineNo) {
        final char q = s.charAt(0);
        if ((s.length() < 2) || (s.charAt(s.length() - 1) != q)) {
            throw new AsmError(lineNo, "испорченная строка " + s);
        }
        final StringBuilder sb = new StringBuilder();
        for (int i = 1; i < s.length() - 1; i++) {
            final char c = s.charAt(i);
            sb.append(c);
            if ((c == q) && (i + 1 < s.length() - 1) && (s.charAt(i + 1) == q)) {
                i++;
            }
        }
        return sb.toString();
    }

    @NotNull
    private static String formatLstRow(final int addr, final @NotNull String hex, final @NotNull SourceLine line) {
        final String a = (addr < 0) ? "    " : String.format("%04X", addr & 0xFFFF);
        return String.format("%s  %-23s %5d  %s", a, hex, line.lineNumber, line.rawLine);
    }

    protected static void addWord(final @NotNull List<Integer> bytes, final int val) {
        bytes.add( val       & 0xFF);
        bytes.add((val >> 8) & 0xFF);
    }

    @NotNull
    protected static String hex16(final int val) {
        return String.format("%04Xh", val & 0xFFFF);
    }

    /**
     * Общий обработчик запуска ассемблера из командной строки ({@code --enc}, {@code -o}, {@code --lst}).
     *
     * @param tool     имя утилиты для справки об использовании
     * @param args     аргументы командной строки
     * @param compiler функция трансляции исходного текста в {@link AsmResult}
     */
    static void executeCli(final @NotNull String   tool,
                           final @NotNull String[] args,
                           final @NotNull BiFunction<String, Charset, AsmResult> compiler) {
        try {
            runCliInternal(tool, args, compiler);
        } catch (final CliError | IOException e) {
            System.err.println(translateDiag(e.getMessage()));
            System.exit(2);
        }
    }

    private static void runCliInternal(final @NotNull String   tool,
                                       final @NotNull String[] args,
                                       final @NotNull BiFunction<String, Charset, AsmResult> compiler) throws IOException {

        String src = null;
        String out = null;
        String lst = null;
        String enc = DEFAULT_CHARSET.name();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--enc" -> {
                    if (++i >= args.length) {
                        throw new CliError("--enc требует кодировку");
                    }
                    enc = args[i];
                }
                case "-o" -> {
                    if (++i >= args.length) {
                        throw new CliError("-o требует файл");
                    }
                    out = args[i];
                }
                case "--lst" -> {
                    if (++i >= args.length) {
                        throw new CliError("--lst требует файл");
                    }
                    lst = args[i];
                }
                default -> {
                    if (args[i].startsWith("-")) {
                        throw new CliError("неизвестный ключ " + args[i]);
                    }
                    if (src != null) {
                        throw new CliError("задано несколько файлов");
                    }
                    src = args[i];
                }
            }
        }
        if (src == null) {
            throw new CliError("использование: " + tool + " файл [--enc имя] [-o файл] [--lst файл]");
        }
        finishCli(src, out, lst, enc, compiler);
    }

    private static void finishCli(final @NotNull  String src,
                                  final @Nullable String out,
                                  final @Nullable String lst,
                                  final @NotNull  String enc,
                                  final @NotNull  BiFunction<String, Charset, AsmResult> compiler) throws IOException {

        final Charset cs;
        try {
            cs = Charset.forName(enc);
        } catch (final Exception _) {
            throw new CliError("кодировка '" + enc + "' неизвестна");
        }

        final Path srcPath  = Paths.get(src);
        final AsmResult res = compiler.apply(loadText(Files.readAllBytes(srcPath), cs, src), cs);
        if (!res.isOk()) {
            res.getErrors().forEach(e -> System.err.println(translateDiag(e)));
            System.err.println("FAIL: " + res.getErrors().size() + " error(s)");
            System.exit(1);
        }

        final String fileName = srcPath.getFileName().toString();
        final int    dot      = fileName.lastIndexOf('.');
        final String binName  = (out != null) ? out : ((dot > 0 ? fileName.substring(0, dot) : fileName) + ".bin");
        final Path binPath    = resolveOutPath(srcPath, binName);
        Files.write(binPath, res.getImage());
        System.out.println("OK origin=" + hex16(res.getOrigin())
                + " size="        + res.getImage().length
                + " end="         + hex16(res.getOrigin() + res.getImage().length - 1)
                + " symbols="     + res.getSymbols().size()
                + " overwritten=" + res.getOverwritten()
                + " -> " + binPath);
        if (lst != null) {
            final List<String> lines = new ArrayList<>();
            lines.add("; " + src);
            lines.addAll(res.getListing());
            Files.write(resolveOutPath(srcPath, lst), lines, StandardCharsets.UTF_8);
        }
    }

    @NotNull
    private static Path resolveOutPath(final @NotNull Path src, final @NotNull String target) {
        final Path p = Paths.get(target);
        return ((target.indexOf('/') >= 0) || (target.indexOf('\\') >= 0) || p.isAbsolute()) ? p : src.resolveSibling(target);
    }

    /**
     * Кодирует машинную инструкцию целевого процессора и записывает её байты через {@link #emitBytes}.
     *
     * @param line разобранная строка исходника
     */
    protected abstract void emitInstruction(@NotNull SourceLine line);

    /**
     * Выполняет цикл схождения символов и два строгих прохода трансляции,
     * возвращая итоговый образ и диагностику в {@link AsmResult}.
     *
     * @return результат ассемблирования
     */
    @NotNull
    protected final AsmResult compile() {
        String prevSnap = symTable.toString();
        for (int pass = 0; pass < MAX_CONV_PASSES; pass++) {
            diagList.clear();
            executePass(false, false);
            final String snap = symTable.toString();
            if (prevSnap.equals(snap)) {
                break;
            }
            prevSnap = snap;
        }
        if (!prevSnap.equals(symTable.toString())) {
            final String names = equNames.isEmpty() ? "(EQU нет)" : String.join(", ", equNames);
            diagList.add("зависимости EQU/DS не сходятся за " + MAX_CONV_PASSES + " проходов; проверьте цикл EQU: " + names);
        }

        executePass(true, false);
        executePass(true, true );

        final byte[] blob = packBinary();
        return new AsmResult(
                 blob,
                (blob.length == 0) ? 0 : minOrigin,
                new TreeMap  <>(symTable),
                new ArrayList<>(lstLines),
                new ArrayList<>(diagList),
                overwriteCount);
    }

    private void executePass(final boolean strict, final boolean emit) {
        curAddr    =  0;
        minOrigin  = -1;
        strictMode = strict;
        emitMode   = emit  ;
        memBytes.clear()   ;
        dsZones .clear()   ;
        equNames.clear()   ;
        overwriteCount = 0 ;

        if (emit) {
            lstLines.clear();
        }
        for (final SourceLine line : program) {
            try {
                if (processLine(line)) {
                    break;
                }
            } catch (final AsmError err) {
                diagList.add(err.getMessage());
            }
        }
    }

    private boolean processLine(final @NotNull SourceLine line) {
        if (line.syntaxError != null) {
            throw line.syntaxError;
        }
        final String op = line.upperInstruction();
        if (line.labelName != null) {
            if ("EQU".equals(op)) {
                processEqu   (line.labelName, line);
                appendListing(-1, line);
                return false;
            }
            registerSymbol(line.labelName, curAddr, line.lineNumber);
        }
        if (op.isEmpty()) {
            appendListing(-1, line);
            return false;
        }
        return switch (op) {
            case "END" -> {
                appendListing(-1, line);
                yield true;
            }
            case "ORG" -> {
                checkOperandCount(line, 1);
                curAddr = evalAddress(line.operands.getFirst(), line.lineNumber);
                appendListing(curAddr, line);
                yield false;
            }
            case "EQU" -> throw new AsmError(line.lineNumber, "EQU требует ИМЯ: и значение");
            case "DS", "DEFS" -> {
                processDs(line);
                yield false;
            }
            case "DB", "DEFB" -> {
                processDb(line);
                yield false;
            }
            case "DW", "DEFW" -> {
                processDw(line);
                yield false;
            }
            default -> {
                emitInstruction(line);
                yield false;
            }
        };
    }

    private void processEqu(final @NotNull String label, final @NotNull SourceLine line) {
        checkOperandCount(line, 1);
        if (strictMode && equNames.contains(label)) {
            throw new AsmError(line.lineNumber, "повторное объявление EQU " + label);
        }
        final int val = evalExpr(line.operands.getFirst(), line.lineNumber);
        if (equNames.contains(label)) {
            final Integer prev = symTable.get(label);
            if ((prev != null) && (prev != val)) {
                throw new AsmError(line.lineNumber, "EQU " + label + " не сходится: было "
                        + hex16(prev) + ", стало "
                        + hex16(val ) + " (цикл?)");
            }
        } else if (unresolvedRef) {
            throw new AsmError(line.lineNumber, "EQU " + label + " ссылается на ещё не определённое имя (цикл?)");
        }
        registerSymbol(label, val, line.lineNumber);
        equNames.add  (label);
    }

    private void processDs(final @NotNull SourceLine line) {
        if (line.operands.isEmpty() || (line.operands.size() > 2)) {
            throw new AsmError(line.lineNumber, line.instruction + ": требует 1..2 операнд(ов), есть " + line.operands.size());
        }
        final int size = evalNonNeg(line.operands.getFirst(), line.lineNumber, "DS");
        if (line.operands.size() == 2) {
            final int fill = evalByte(line.operands.get(1), line.lineNumber);
            final List<Integer> bytes = Collections.nCopies(size, fill);
            emitBytes(line, bytes);
            return;
        }
        final int base = curAddr;
        stepAddr(curAddr, size, line.lineNumber);
        if (size > 0) {
            dsZones.add(new int[]{base, size});
            if ((minOrigin > base) || (minOrigin < 0)) {
                 minOrigin = base;
            }
        }
        if (emitMode) {
            appendReserveListing(base, size, line);
        }
    }

    protected final void stepAddr(final int from, final int len, final int lineNo) {
        if ((from + len) > 0x10000) {
            throw new AsmError(lineNo, "адрес "
                    + hex16(from + len) + " выходит за 64 КБ (начало "
                    + hex16(from) + ", байтов " + len + ")");
        }
        curAddr = from + len;
    }

    private void processDb(final @NotNull SourceLine line) {
        if (line.operands.isEmpty()) {
            throw new AsmError(line.lineNumber, line.instruction + ": нет операндов");
        }
        final List<Integer> out = new ArrayList<>();
        for (final String item : line.operands) {
            if (item.isEmpty()) {
                throw new AsmError(line.lineNumber, "пустой элемент списка DB");
            }
            final char first = item.charAt(0);
            if (((first == '\'') || (first == '\"')) && isSingleQuotedString(item)) {
                for (final byte b : stripQuotes(item, line.lineNumber).getBytes(cs)) {
                    out.add(b & 0xFF);
                }
            } else {
                out.add(evalByte(item, line.lineNumber));
            }
        }
        emitBytes(line, out);
    }

    private void processDw(final @NotNull SourceLine line) {
        if (line.operands.isEmpty()) {
            throw new AsmError(line.lineNumber, line.instruction + ": нет операндов");
        }
        final List<Integer> out = new ArrayList<>();
        for (final String item : line.operands) {
            if (item.isEmpty()) {
                throw new AsmError(line.lineNumber, "пустой элемент списка DW");
            }
            if ((item.charAt(0) == '\'') || (item.charAt(0) == '\"')) {
                throw new AsmError(line.lineNumber, "строка в DW");
            }
            addWord(out, evalWord(item, line.lineNumber));
        }
        emitBytes(line, out);
    }

    protected final void emitBytes(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
        final int start = curAddr;
        stepAddr(start, bytes.size(), line.lineNumber);
        if (bytes.isEmpty()) {
            return;
        }
        if ((minOrigin > start) || (minOrigin < 0)) {
             minOrigin = start;
        }
        if (emitMode) {
            int firstOver = -1;
            for (int i = 0; i < bytes.size(); i++) {
                if (memBytes.containsKey(start + i)) {
                    if (firstOver < 0) {
                        firstOver = start + i;
                    }
                    overwriteCount++;
                }
            }
            for (int i = 0; i < bytes.size(); i++) {
                memBytes.put(start + i, bytes.get(i) & 0xFF);
            }
            appendBytesListing(start, bytes, line, firstOver);
        }
    }

    protected final void appendListing(final int addr, final @NotNull SourceLine line) {
        lstLines.add(formatLstRow(addr, "", line));
    }

    private void appendReserveListing(final int addr, final int len, final @NotNull SourceLine line) {
        lstLines.add(formatLstRow(addr, "(рез " + hex16(len) + ')', line));
    }

    private void appendBytesListing(final int addr,
                                    final @NotNull List<Integer> bytes,
                                    final @NotNull SourceLine    line ,
                                    final int firstOver) {

        final String      note = (firstOver < 0) ? "" : (" ;!!! перезапись " + hex16(firstOver));
        final StringBuilder sb = new StringBuilder();
        for (final int b : bytes) {
            if (!sb.isEmpty()) {
                 sb.append(' ');
            }
            sb.append(String.format("%02X", b & 0xFF));
        }
        final String full = sb.toString();
        if (bytes.size()  > BYTES_PER_LST_LINE) {
            final int cut = BYTES_PER_LST_LINE * 3 - 1;
            lstLines.add(formatLstRow(addr, full.substring(0, cut), line) + note);
            for (int off = BYTES_PER_LST_LINE; off < bytes.size(); off += BYTES_PER_LST_LINE) {
                final int end = Math.min(off + BYTES_PER_LST_LINE, bytes.size());
                final StringBuilder tail = new StringBuilder();
                for (int i = off; i < end; i++) {
                    if (!tail.isEmpty()) {
                        tail.append(' ');
                    }
                    tail.append(String.format("%02X", bytes.get(i) & 0xFF));
                }
                lstLines.add(String.format("      %-23s %5d", tail, line.lineNumber));
            }
        } else {
            lstLines.add(formatLstRow(addr, full, line) + note);
        }
    }

    private void registerSymbol(final @NotNull String name, final int val, final int lineNo) {
        final Integer old = symTable.get(name);
        if ((old != null) && !strictMode && (old != val)) {
            symTable.put(name, val);
            return;
        }
        if ((old != null) && (old != val)) {
            throw new AsmError(lineNo, "повтор имени " + name + ": " + hex16(old) + " и " + hex16(val));
        }
        symTable.put(name, val);
    }

    private byte[] packBinary() {
        if (memBytes.isEmpty() && dsZones.isEmpty()) {
            diagList.add("образ не заполнялся");
            return new byte[0];
        }
        int low  = minOrigin;
        int high = memBytes.isEmpty() ? Integer.MIN_VALUE : memBytes.lastKey();
        for (final int[] zone : dsZones) {
            high = Math.max(high, zone[0] + zone[1] - 1);
        }
        if (high > 0xFFFF) {
            diagList.add("адрес " + hex16(high) + " выходит за 64 КБ (начало " + hex16(low) + ")");
            return new byte[0];
        }
        final    byte[] blob     = new    byte[high - low + 1];
        final boolean[] reserved = new boolean[blob.length];
        for (final int[] zone : dsZones) {
            final int from = Math.max(zone[0], low);
            final int to   = Math.min(zone[0] + zone[1] - 1, high);
            for (int a = from; a <= to; a++) {
                reserved[a - low] = true;
            }
        }
        final List<int[]> holes = new ArrayList<>();
        int holeStart = -1;
        for (int a = low; a <= high; a++) {
            if (!memBytes.containsKey(a) && !reserved[a - low]) {
                if (holeStart < 0) {
                    holeStart = a;
                }
            } else if (holeStart >= 0) {
                holes.add(new int[]{holeStart, a - 1});
                holeStart = -1;
            }
        }
        if (holeStart >= 0) {
            holes.add(new int[]{holeStart, high});
        }
        if (!holes.isEmpty()) {
            final StringBuilder sb = new StringBuilder("дыры:");
            for (int i = 0; i < Math.min(holes.size(), 10); i++) {
                sb.append(' ').append(hex16(holes.get(i)[0]));
                if (holes.get(i)[1] != holes.get(i)[0]) {
                    sb.append('-').append(hex16(holes.get(i)[1]));
                }
            }
            if (holes.size() > 10) {
                sb.append(" ... всего ").append(holes.size());
            }
            diagList.add(sb.toString());
        }
        for (final var e : memBytes.entrySet()) {
            blob[e.getKey() - low] = e.getValue().byteValue();
        }
        return blob;
    }

    protected final void checkOperandCount(final @NotNull SourceLine line, final int expected) {
        if (line.operands.size() != expected) {
            throw new AsmError(
                    line.lineNumber,
                    line.instruction + ": требует " + expected + " операнд(ов), есть " + line.operands.size());
        }
    }

    protected final int evalExpr(final @NotNull String expr, final int lineNo) {
        unresolvedRef = false;
        return new ExprParser(expr, lineNo, curAddr).eval();
    }

    protected final int evalByte(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < -128) || (val > 255)) {
            throw new AsmError(lineNo, val + " не байт");
        }
        return val & 0xFF;
    }

    protected final int evalWord(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < -32768) || (val > 0xFFFF)) {
            throw new AsmError(lineNo, val + " не слово");
        }
        return val & 0xFFFF;
    }

    protected final int evalAddress(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < 0) || (val > 0xFFFF)) {
            throw new AsmError(lineNo, "адрес " + hex16(val) + " некорректен");
        }
        return val;
    }

    protected final int evalNonNeg(final @NotNull String expr, final int lineNo, final @NotNull String tag) {
        final int val = evalExpr(expr, lineNo);
        if ((val < 0) || (val > 0x10000)) {
            throw new AsmError(lineNo, tag + ": некорректный размер " + val);
        }
        return val;
    }

    private final class ExprParser {
        private final String rawExpr ;
        private final int    lineNo  ;
        private final int    hereAddr;
        private final List<Object> tokens = new ArrayList<>();
        private int pos;

        ExprParser(final @NotNull String rawExpr, final int lineNo, final int hereAddr) {
            this.rawExpr  = rawExpr ;
            this.lineNo   = lineNo  ;
            this.hereAddr = hereAddr;
            tokenize();
        }

        private static boolean isRadixDigits(final @NotNull String s, final int radix) {
            if (s.isEmpty()) {
                return false;
            }
            for (int i = 0; i < s.length(); i++) {
                if (Character.digit(s.charAt(i), radix) < 0) {
                    return false;
                }
            }
            return true;
        }

        int eval() {
            final int res = parseOr();
            if (pos < tokens.size()) {
                throw new AsmError(lineNo, "мусор в конце выражения '" + rawExpr + "'");
            }
            return res;
        }

        private void tokenize() {
            int i = 0;
            while (i < rawExpr.length()) {
                final char ch = rawExpr.charAt(i);
                if (Character.isWhitespace(ch)) {
                    i++;
                } else if ("+-*/()".indexOf(ch) >= 0) {
                    tokens.add(String.valueOf(ch));
                    i++;
                } else if ((ch == '\'') || (ch == '\"')) {
                    i = readCharLiteral(i);
                } else if ((ch == '$') && ((i + 1 >= rawExpr.length()) || !isIdentChar(rawExpr.charAt(i + 1)))) {
                    tokens.add(hereAddr);
                    i++;
                } else {
                    final int start = i;
                    while ((i < rawExpr.length()) && !Character.isWhitespace(rawExpr.charAt(i))
                            && ("+-*/()'\"".indexOf(rawExpr.charAt(i)) < 0)) {
                        i++;
                    }
                    tokens.add(parseTokenAtom(rawExpr.substring(start, i)));
                }
            }
        }

        private int readCharLiteral(int idx) {
            final char quote = rawExpr.charAt(idx++);
            final StringBuilder sb = new StringBuilder();
            while (true) {
                if (idx >= rawExpr.length()) {
                    throw new AsmError(lineNo, "не закрыт символьный литерал в '" + rawExpr + "'");
                }
                final char ch = rawExpr.charAt(idx);
                if (ch == quote) {
                    if ((idx + 1 < rawExpr.length()) && (rawExpr.charAt(idx + 1) == quote)) {
                        sb.append(quote);
                        idx += 2;
                    } else {
                        idx++;
                        break;
                    }
                } else {
                    sb.append(ch);
                    idx++;
                }
            }
            final byte[] bytes = sb.toString().getBytes(cs);
            tokens.add(bytes.length == 0 ? 0 : (bytes[0] & 0xFF));
            return idx;
        }

        @NotNull
        private Object parseTokenAtom(final @NotNull String w) {
            final char last = w.charAt(w.length() - 1);
            final String body = w.substring(0, w.length() - 1);
            if (((last == 'h') || (last == 'H')) && isRadixDigits(body, 16)) {
                return parseIntRadix(body, 16, w);
            }
            if (((last == 'b') || (last == 'B')) && isRadixDigits(body, 2)) {
                if (body.length() > 31) {
                    throw new AsmError(lineNo, "двоичное число не помещается в 32 бита");
                }
                return Integer.parseInt(body, 2);
            }
            if (((last == 'd') || (last == 'D')) && isRadixDigits(body, 10)) {
                return parseIntRadix(body, 10, w);
            }
            if (isRadixDigits(w, 10)) {
                return parseIntRadix(w, 10, w);
            }
            final String up = w.toUpperCase(Locale.ROOT);
            if (   "AND" .equals(up)
                || "OR"  .equals(up)
                || "XOR" .equals(up)
                || "MOD" .equals(up)
                || "LOW" .equals(up)
                || "HIGH".equals(up)) {
                return up;
            }
            final Integer val = symTable.get(w);
            if (val != null) {
                return val;
            }
            // RAMFOS метки
            if (   ( w.length()  ==   3)
                && ((w.charAt(0) == 'C') || (w.charAt(0) == 'T'))
                && isRadixDigits(w.substring(1), 16)) {
                return ((w.charAt(0) == 'C') ? 0xC800 : 0xF800) + Integer.parseInt(w.substring(1), 16);
            }
            if (strictMode) {
                throw new AsmError(lineNo, (equNames.contains(w)
                        ? "цикл или неразрешимая ссылка в EQU " + w
                        : "неизвестный символ '" + w + "'"), AsmError.KIND_UNKNOWN_SYMBOL);
            }
            unresolvedRef = true;
            return 0;
        }

        private int parseIntRadix(final @NotNull String digits, final int radix, final @NotNull String orig) {
            try {
                final long v = Long.parseLong(digits, radix);
                if ((v < Integer.MIN_VALUE) || (v > Integer.MAX_VALUE)) {
                    throw new AsmError(lineNo, "число не помещается в 32 бита '" + orig + "'");
                }
                return (int) v;
            } catch (final NumberFormatException _) {
                throw new AsmError(lineNo, "число не помещается в 32 бита '" + orig + "'");
            }
        }

        private boolean matchOp(final @NotNull String op) {
            if ((pos < tokens.size()) && op.equals(tokens.get(pos))) {
                pos++;
                return true;
            }
            return false;
        }

        private int parseOr() {
            int v = parseXor();
            while (matchOp("OR")) {
                v |= parseXor();
            }
            return v;
        }

        private int parseXor() {
            int v = parseAnd();
            while (matchOp("XOR")) {
                v ^= parseAnd();
            }
            return v;
        }

        private int parseAnd() {
            int v = parseAdd();
            while (matchOp("AND")) {
                v &= parseAdd();
            }
            return v;
        }

        private int parseAdd() {
            int v = parseMul();
            while (pos < tokens.size()) {
                if (matchOp("+")) {
                    v += parseMul();
                } else if (matchOp("-")) {
                    v -= parseMul();
                } else {
                    break;
                }
            }
            return v;
        }

        private int parseMul() {
            int v = parseUnary();
            while (pos < tokens.size()) {
                if (matchOp("*")) {
                    v *= parseUnary();
                } else if (matchOp("/")) {
                    final int d = parseUnary();
                    if (d == 0) {
                        throw new AsmError(lineNo, "деление на ноль в '" + rawExpr + "'");
                    }
                    if ((v == Integer.MIN_VALUE) && (d == -1)) {
                        throw new AsmError(lineNo, "переполнение при делении в '" + rawExpr + "'");
                    }
                    v /= d;
                } else if (matchOp("MOD")) {
                    final int d = parseUnary();
                    if (d == 0) {
                        throw new AsmError(lineNo, "деление на ноль в '" + rawExpr + "'");
                    }
                    v %= d;
                } else {
                    break;
                }
            }
            return v;
        }

        private int parseUnary() {
            if (matchOp("-")) {
                return -parseUnary();
            }
            if (matchOp("+")) {
                return parseUnary();
            }
            if (matchOp("LOW")) {
                return parseUnary() & 0xFF;
            }
            if (matchOp("HIGH")) {
                return (parseUnary() >> 8) & 0xFF;
            }
            return parsePrimary();
        }

        private int parsePrimary() {
            if (pos >= tokens.size()) {
                throw new AsmError(lineNo, "обрыв выражения '" + rawExpr + "'");
            }
            final Object tok = tokens.get(pos++);
            if (tok instanceof Integer num) {
                return num;
            }
            if ("(".equals(tok)) {
                final int v = parseOr();
                if (!matchOp(")")) {
                    throw new AsmError(lineNo, "нет ')' в '" + rawExpr + "'");
                }
                return v;
            }
            throw new AsmError(lineNo, "неожиданная лексема в '" + rawExpr + "'");
        }
    }
}
