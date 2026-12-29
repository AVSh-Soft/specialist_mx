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
 * Наследники ({@link Asm8080}, {@link AsmZ80}) реализуют только кодирование инструкций CPU;
 * условная сборка ({@code if/else/endif}), блок повтора {@code rept}, директива {@code error}
 * и заголовочные директивы чужих диалектов ({@code title}/.title, {@code aseg},
 * {@code .z80}/{@code .8080}) обрабатываются в проходах здесь.
 *
 * @see AsmLexer
 * @see AsmMacro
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
    final List<SourceLine> program;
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
    /** Признак конца трансляции: строка END внутри взятой ветки/репта останавливает весь проход. */
    private   boolean fStopPass;

    AbstractAsm(final @NotNull Charset cs, final @NotNull List<SourceLine> program) {
        this.cs      = cs;
        this.program = program;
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

        int i = 0;
        while (i < args.length) {
            final String arg = args[i++];
            switch (arg) {
                case "--enc" -> {
                    if (i >= args.length) {
                        throw new CliError("--enc требует кодировку");
                    }
                    enc = args[i++];
                }
                case "-o" -> {
                    if (i >= args.length) {
                        throw new CliError("-o требует файл");
                    }
                    out = args[i++];
                }
                case "--lst" -> {
                    if (i >= args.length) {
                        throw new CliError("--lst требует файл");
                    }
                    lst = args[i++];
                }
                default -> {
                    if (arg.startsWith("-")) {
                        throw new CliError("неизвестный ключ " + arg);
                    }
                    if (src != null) {
                        throw new CliError("задано несколько файлов");
                    }
                    src = arg;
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

    /** true = строка целиком является кавыченным строковым литералом ('' внутри — экранирование). */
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

    /** Снимает внешние кавычки и сворачивает удвоенные; испорченная строка — ошибка. */
    @NotNull
    private static String stripQuotes(final @NotNull String s, final int lineNo) {
        final char q = s.charAt(0);
        if ((s.length() < 2) || (s.charAt(s.length() - 1) != q)) {
            throw new AsmError(lineNo, "испорченная строка " + s);
        }
        final StringBuilder sb = new StringBuilder();
        int i = 1;
        while (i < s.length() - 1) {
            final char c = s.charAt(i);
            sb.append(c);
            if ((c == q) && (i + 1 < s.length() - 1) && (s.charAt(i + 1) == q)) {
                i += 2;
            } else {
                i++;
            }
        }
        return sb.toString();
    }

    @NotNull
    private static String formatLstRow(final int addr, final @NotNull String hex, final @NotNull SourceLine line) {
        final String a = (addr < 0) ? "    " : String.format("%04X", addr & 0xFFFF);
        return String.format("%s  %-23s %5s  %s", a, hex, lstLineNumber(line), line.rawLine);
    }

    /** Номер строки листинга: развёрнутые из макросов строки помечаются плюсом. */
    @NotNull
    private static String lstLineNumber(final @NotNull SourceLine line) {
        return (line.origin == null) ? Integer.toString(line.lineNumber) : ("+" + line.lineNumber);
    }

    /** true = директива макро-диалекта или чужой диалект; метка перед ней не разрешена. */
    private static boolean isDialectDirective(final @NotNull String op) {
        return switch (op) {
            case DIR_IF, DIR_ELSE, DIR_ENDIF, DIR_REPT, DIR_ERROR, "TITLE", ".TITLE", "ASEG", ".Z80", ".8080" -> true;
            default -> false;
        };
    }

    /** Цепочка вызовов для диагностики развёрнутой строки: «строка корня → … → строка вызова». */
    @NotNull
    private static String originChainSuffix(final @NotNull SourceLine line) {
        if (line.origin == null) {
            return "";
        }
        final Deque<Integer> calls = new ArrayDeque<>();
        for (SourceLine o = line; o.origin != null; o = o.origin) {
            calls.addFirst(o.origin.lineNumber);
        }
        final StringBuilder sb = new StringBuilder(" (развёрнуто из строки ");
        while (!calls.isEmpty()) {
            sb.append(calls.removeFirst());
            if (!calls.isEmpty()) {
                sb.append(" → ");
            }
        }
        return sb.append(')').toString();
    }

    /** Текст условия/счётчика: операнды строки, склеенные пробелами. */
    @NotNull
    private static String conditionText(final @NotNull SourceLine line) {
        return String.join(" ", line.operands);
    }

    /**
     * Кодирует машинную инструкцию целевого процессора и записывает её байты через {@link #emitBytes}.
     *
     * @param line разобранная строка исходника
     */
    abstract void emitInstruction(@NotNull SourceLine line);

    /** true = инструмент собирает для Z80; сверка директив режима {@code .z80}/{@code .8080}. */
    protected abstract boolean targetsZ80();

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
        final boolean converged = prevSnap.equals(symTable.toString());

        // Диагностика раундов в итог не попадает: строгие проходы повторяют
        // её на сошедшейся таблице, иначе каждая ошибка задваивается.
        diagList.clear();
        executePass(true, false);
        executePass(true, true );

        if (!converged) {
            final String names = equNames.isEmpty() ? "(EQU нет)" : String.join(", ", equNames);
            diagList.add("зависимости EQU/DS не сходятся за " + MAX_CONV_PASSES + " проходов; проверьте цикл EQU: " + names);
        }

        final byte[] blob = packBinary();
        return new AsmResult(
                 blob,
                (blob.length == 0) ? 0 : minOrigin,
                new TreeMap  <>(symTable),
                new ArrayList<>(lstLines),
                new ArrayList<>(diagList),
                overwriteCount);
    }

    /**
     * Сдвигает текущий адрес на {@code len} байтов с контролем верхней границы 64 КБ.
     *
     * @param from   адрес начала блока
     * @param len    длина блока в байтах
     * @param lineNo строка исходника для диагностики
     */
    protected final void stepAddr(final int from, final int len, final int lineNo) {
        if ((from + len) > 0x10000) {
            throw new AsmError(lineNo, "адрес "
                    + hex16(from + len) + " выходит за 64 КБ (начало "
                    + hex16(from) + ", байтов " + len + ")");
        }
        curAddr = from + len;
    }

    /**
     * Записывает байты блока в образ по текущему адресу и сдвигает его.
     * Фактическая запись, подсчёт перезаписей и листинг выполняются только
     * в листинговом проходе: предыдущие идут ради сошедшейся таблицы символов.
     *
     * @param line  строка исходника (для листинга и диагностики)
     * @param bytes байты блока
     */
    final void emitBytes(final @NotNull SourceLine line, final @NotNull List<Integer> bytes) {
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

    /**
     * Добавляет строку листинга без машинного кода (метка, директива, пустая строка).
     *
     * @param addr выводимый адрес или {@code -1}, если адреса у строки нет
     * @param line строка исходника
     */
    final void appendListing(final int addr, final @NotNull SourceLine line) {
        lstLines.add(formatLstRow(addr, "", line));
    }

    /**
     * Проверяет точное число операндов команды или директивы.
     *
     * @param line     строка исходника
     * @param expected ожидаемое число операндов
     * @throws AsmError когда операндов не ровно {@code expected}
     */
    final void checkOperandCount(final @NotNull SourceLine line, final int expected) {
        if (line.operands.size() != expected) {
            throw new AsmError(
                    line.lineNumber,
                    line.instruction + ": требует " + expected + " операнд(ов), есть " + line.operands.size());
        }
    }

    /**
     * Вычисляет выражение с таблицей символов и текущим адресом ({@code $}).
     * Неизвестные имена в раундах разрешения зависимостей дают ноль и взводят
     * {@link #unresolvedRef}; строгий проход обязан получить разрешённое выражение.
     *
     * @param expr   текст выражения
     * @param lineNo строка исходника для диагностики
     * @return значение выражения (32-битное целое)
     */
    protected final int evalExpr(final @NotNull String expr, final int lineNo) {
        unresolvedRef = false;
        return new ExprParser(expr, lineNo, curAddr).eval();
    }

    /** Вычисляет выражение и контролирует окно байта −128..255. */
    protected final int evalByte(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < -128) || (val > 255)) {
            throw new AsmError(lineNo, val + " не байт");
        }
        return val & 0xFF;
    }

    /** Вычисляет выражение и контролирует окно слова −32768..65535. */
    protected final int evalWord(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < -32768) || (val > 0xFFFF)) {
            throw new AsmError(lineNo, val + " не слово");
        }
        return val & 0xFFFF;
    }

    /** Вычисляет выражение и контролирует диапазон адреса 0..FFFFh. */
    protected final int evalAddress(final @NotNull String expr, final int lineNo) {
        final int val = evalExpr(expr, lineNo);
        if ((val < 0) || (val > 0xFFFF)) {
            throw new AsmError(lineNo, "адрес " + hex16(val) + " некорректен");
        }
        return val;
    }

    /**
     * Вычисляет размер DS или счётчик rept: неотрицательное значение не выше 10000h.
     * В раундах разрешения зависимостей при неразрешённых именах возвращает ноль,
     * не проверяя диапазон: промежуточное значение собирается из нулей и бывает
     * мусорным (в том числе отрицательным) — ни DS, ни rept до сошедшейся таблицы
     * разворачивать нельзя; строгий проход обязан увидеть готовое значение.
     */
    protected final int evalNonNeg(final @NotNull String expr, final int lineNo, final @NotNull String tag) {
        final int val = evalExpr(expr, lineNo);
        if (!strictMode && unresolvedRef) {
            return 0;
        }
        if ((val < 0) || (val > 0x10000)) {
            throw new AsmError(lineNo, tag + ": некорректный размер " + val);
        }
        return val;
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
        fStopPass   = false;

        if (emit) {
            lstLines.clear();
            // Листинговый проход — финальный: его список диагностик и есть итоговый,
            // копии предыдущих проходов (раунды, первый строгий) не нужны.
            diagList.clear();
        }
        processRange(0, program.size());
    }

    /**
     * Обрабатывает диапазон программы [from, to). Блоки {@code if}/{@code rept}
     * размечают границы ветвей и повторов структурно: невзятый диапазон
     * пропускается без вычисления выражений, взятый проходит тем же механизмом
     * строк рекурсивно.
     */
    private void processRange(final int from, final int to) {
        int i = from;
        while ((i < to) && !fStopPass) {
            final SourceLine line = program.get(i);
            try {
                if (line.syntaxError != null) {
                    throw line.syntaxError;
                }
                final String op = line.upperInstruction();
                if ((line.labelName != null) && isDialectDirective(op)) {
                    throw new AsmError(line.lineNumber, "метка не разрешается перед '" + op.toLowerCase(Locale.ROOT) + "'");
                }
                switch (op) {
                    case DIR_IF -> {
                        i = processIfBlock(i, to);
                        continue;
                    }
                    case DIR_REPT -> {
                        i = processReptBlock(i, to);
                        continue;
                    }
                    case DIR_ELSE -> throw new AsmError(line.lineNumber, "else вне блока if");
                    case DIR_ENDIF -> throw new AsmError(line.lineNumber, "endif вне блока if");
                    case DIR_MACRO, DIR_ENDM -> {
                        // Определения снимает стадия развёртки; сюда строки попадают,
                        // только когда развёртка сорвалась и её ошибки уже выданы.
                        appendListing(-1, line);
                        i++;
                        continue;
                    }
                    case DIR_LOCAL -> throw new AsmError(line.lineNumber, "local вне тела макроса");
                    case DIR_ERROR -> {
                        final String text = String.join(" ", line.operands).trim();
                        throw new AsmError(line.lineNumber,
                                "error: " + (text.isEmpty() ? "(текст не задан)" : text));
                    }
                    case "TITLE", ".TITLE" -> {
                        if (line.operands.size() > 1) {
                            throw new AsmError(line.lineNumber, line.instruction
                                    + ": ждал 0..1 операнд(ов), есть " + line.operands.size());
                        }
                        appendListing(-1, line);
                        i++;
                        continue;
                    }
                    case "ASEG" -> {
                        checkOperandCount(line, 0);
                        appendListing(-1, line);
                        i++;
                        continue;
                    }
                    case ".Z80", ".8080" -> {
                        checkOperandCount(line, 0);
                        final boolean dirZ80 = ".Z80".equals(op);
                        if (dirZ80 != targetsZ80()) {
                            throw new AsmError(line.lineNumber, line.instruction
                                    + ": исходник другого процессора — собирайте его ассемблером "
                                    + (dirZ80 ? "AsmZ80" : "Asm8080"));
                        }
                        appendListing(-1, line);
                        i++;
                        continue;
                    }
                    default -> {
                        //
                    }
                }
                if (processLine(line)) {
                    fStopPass = true;
                }
            } catch (final AsmError err) {
                diagList.add(err.getMessage() + originChainSuffix(line));
            }
            i++;
        }
    }

    /**
     * Обрабатывает блок {@code if [else] endif}; возвращает индекс строки за закрывающим
     * {@code endif}. Условие вычисляется на каждом проходе; невзятая ветка не вычисляется
     * вовсе — в том числе её вложенные {@code if} не проверяются на синтаксис.
     */
    private int processIfBlock(final int start, final int to) {
        final SourceLine line = program.get(start);
        if (line.labelName != null) {
            throw new AsmError(line.lineNumber, "метка не разрешается перед 'if'");
        }
        if (line.operands.isEmpty()) {
            throw new AsmError(line.lineNumber, "if: нет выражения условия");
        }
        int elseIdx = -1;
        int endIdx  = -1;
        int depth   =  1;
        for (int j = start + 1; (j < to) && (endIdx < 0); j++) {
            final SourceLine probe = program.get(j);
            switch (probe.upperInstruction()) {
                case DIR_IF -> depth++;
                case DIR_ELSE -> {
                    if (depth == 1) {
                        if (elseIdx >= 0) {
                            throw new AsmError(probe.lineNumber, "повторный else в блоке if");
                        }
                        elseIdx = j;
                    }
                }
                case DIR_ENDIF -> {
                    depth--;
                    if (depth == 0) {
                        endIdx = j;
                    }
                }
                default -> {
                    //
                }
            }
        }
        if (endIdx < 0) {
            throw new AsmError(line.lineNumber, "if без парного endif");
        }
        final boolean taken = (evalExpr(conditionText(line), line.lineNumber) != 0);
        if (taken) {
            processRange(start + 1, (elseIdx < 0) ? endIdx : elseIdx);
        } else if (elseIdx >= 0) {
            processRange(elseIdx + 1, endIdx);
        }
        return fStopPass ? to : endIdx + 1;
    }

    /**
     * Обрабатывает блок {@code rept … endm}; возвращает индекс строки за закрывающим
     * {@code endm}. Счётчик — выражение прохода: может ссылаться на метки и {@code $}.
     */
    private int processReptBlock(final int start, final int to) {
        final SourceLine line = program.get(start);
        if (line.labelName != null) {
            throw new AsmError(line.lineNumber, "метка не разрешается перед 'rept'");
        }
        if (line.operands.isEmpty()) {
            throw new AsmError(line.lineNumber, "rept: нет выражения счётчика");
        }
        int endIdx = -1;
        int depth  =  1;
        for (int j = start + 1; (j < to) && (endIdx < 0); j++) {
            switch (program.get(j).upperInstruction()) {
                case DIR_REPT -> depth++;
                case DIR_ENDM -> {
                    depth--;
                    if (depth == 0) {
                        endIdx = j;
                    }
                }
                default -> {
                    //
                }
            }
        }
        if (endIdx < 0) {
            throw new AsmError(line.lineNumber, "rept без парного endm");
        }
        final int count = evalNonNeg(conditionText(line), line.lineNumber, DIR_REPT);
        for (int k = 0; (k < count) && !fStopPass; k++) {
            processRange(start + 1, endIdx);
        }
        return fStopPass ? to : endIdx + 1;
    }

    private boolean processLine(final @NotNull SourceLine line) {
        if (line.syntaxError != null) {
            throw line.syntaxError;
        }
        final String op = line.upperInstruction();
        if (line.labelName != null) {
            if (DIR_EQU.equals(op)) {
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
            case DIR_END -> {
                appendListing(-1, line);
                yield true;
            }
            case DIR_ORG -> {
                checkOperandCount(line, 1);
                curAddr = evalAddress(line.operands.getFirst(), line.lineNumber);
                appendListing(curAddr, line);
                yield false;
            }
            case DIR_EQU -> throw new AsmError(line.lineNumber, "EQU требует ИМЯ: и значение");
            case DIR_DS, DIR_DEFS -> {
                processDs(line);
                yield false;
            }
            case DIR_DB, DIR_DEFB -> {
                processDb(line);
                yield false;
            }
            case DIR_DW, DIR_DEFW -> {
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
        final int size = evalNonNeg(line.operands.getFirst(), line.lineNumber, DIR_DS);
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
                lstLines.add(String.format("      %-23s %5s", tail, lstLineNumber(line)));
            }
        } else {
            lstLines.add(formatLstRow(addr, full, line) + note);
        }
    }

    /**
     * Регистрирует метку или имя EQU. В раундах разрешения зависимостей
     * значение может уточняться — символ перезаписывается молча; строгий
     * проход считает расхождение значений повтором имени.
     */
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

    /**
     * Собирает непрерывный бинарный образ от младшего занятого адреса до старшего.
     * Резервы DS оставляют нулевые байты на месте; дыры между блоками дают
     * диагностику, но сборке не мешают.
     */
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
            final int res = parseCompare();
            if (pos < tokens.size()) {
                throw new AsmError(lineNo, "мусор в конце выражения '" + rawExpr + "'");
            }
            return res;
        }

        /** Сравнения eq/ne/lt/le/gt/ge — операторы-слова с самым низким приоритетом; результат −1/0. */
        private int parseCompare() {
            int v = parseOr();
            while (pos < tokens.size()) {
                if (matchOp(OP_EQ)) {
                    v = (v == parseOr()) ? -1 : 0;
                } else if (matchOp(OP_NE)) {
                    v = (v == parseOr()) ? 0 : -1;
                } else if (matchOp(OP_LT)) {
                    final int r = parseOr();
                    v = (v <  r) ? -1 : 0;
                } else if (matchOp(OP_LE)) {
                    final int r = parseOr();
                    v = (v <= r) ? -1 : 0;
                } else if (matchOp(OP_GT)) {
                    final int r = parseOr();
                    v = (v >  r) ? -1 : 0;
                } else if (matchOp(OP_GE)) {
                    final int r = parseOr();
                    v = (v >= r) ? -1 : 0;
                } else {
                    return v;
                }
            }
            return v;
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
            if (OPERATOR_WORDS.contains(up)) {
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
            while (matchOp(OP_OR)) {
                v |= parseXor();
            }
            return v;
        }

        private int parseXor() {
            int v = parseAnd();
            while (matchOp(OP_XOR)) {
                v ^= parseAnd();
            }
            return v;
        }

        private int parseAnd() {
            int v = parseAdd();
            while (matchOp(OP_AND)) {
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
                } else if (matchOp(OP_MOD)) {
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
            if (matchOp(OP_LOW)) {
                return parseUnary() & 0xFF;
            }
            if (matchOp(OP_HIGH)) {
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
                final int v = parseCompare();
                if (!matchOp(")")) {
                    throw new AsmError(lineNo, "нет ')' в '" + rawExpr + "'");
                }
                return v;
            }
            throw new AsmError(lineNo, "неожиданная лексема в '" + rawExpr + "'");
        }
    }
}
